package facet.mcp.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import facet.mcp.homeassistant.Integrations;
import facet.mcp.tools.FaceIndex;
import facet.mcp.tools.FacetNetwork;
import facet.mcp.tools.NotesTool;
import facet.mcp.tools.ReminderTool;
import facet.mcp.tools.SystemStatusTool;
import facet.mcp.tools.VoiceIndex;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * What the dashboard at / shows (static/index.html): GET /dashboard/data, and POST /dashboard/backup
 * for a backup now. Both need the admin key (PeopleGuard), as /stats does: the latest calls carry
 * what was asked.
 *
 * health: one line per part, {name, state: ok | off | bad, said, fix}. "off" is something nobody set
 * up, "bad" something set up that isn't working; fix says what to do about either.
 */
@RestController
public class DashboardController {

    private static final long HEALTH_FOR = 30_000;     // the checks ask other machines: not on every refresh

    private final CallStats stats;
    private final FacetNetwork facets;
    private final FaceIndex faces;
    private final VoiceIndex voices;
    private final Sync sync;
    private final MusicController music;
    private final Integrations integrations;
    private final ReminderTool reminders;
    private final NotesTool notes;
    private final SystemStatusTool system;
    private final Backup backup;
    private final MusicCopy copy;
    private final Db db;
    private final String embedUrl, embedModel, visionUrl, visionModel;
    private final Path plexToken, giphyKey;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final long started = System.currentTimeMillis();
    private List<Map<String, Object>> health = List.of(), services = List.of();
    private long checked;

    public DashboardController(CallStats stats, FacetNetwork facets, FaceIndex faces, VoiceIndex voices, Sync sync, MusicController music,
                               Integrations integrations, ReminderTool reminders, NotesTool notes, SystemStatusTool system, Backup backup, MusicCopy copy,
                               @Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                               @Value("${mcp.memory.embed-url:}") String embedUrl, @Value("${mcp.memory.embed-model:}") String embedModel,
                               @Value("${mcp.rooms.vision-url:}") String visionUrl, @Value("${mcp.rooms.vision-model:}") String visionModel,
                               @Value("${mcp.plex.token-file:}") String plexToken, @Value("${mcp.giphy.key-file:}") String giphyKey) {
        this.stats = stats;
        this.facets = facets;
        this.faces = faces;
        this.voices = voices;
        this.sync = sync;
        this.music = music;
        this.integrations = integrations;
        this.reminders = reminders;
        this.notes = notes;
        this.system = system;
        this.backup = backup;
        this.copy = copy;
        this.db = Db.at(dataDir);
        this.embedUrl = embedUrl.strip();
        this.embedModel = embedModel.strip();
        this.visionUrl = visionUrl.strip();
        this.visionModel = visionModel.strip();
        this.plexToken = Path.of(plexToken);
        this.giphyKey = Path.of(giphyKey);
    }

    @GetMapping("/dashboard/data")
    public Map<String, Object> data() {
        check();
        Map<String, Object> out = new LinkedHashMap<>();
        String version = getClass().getPackage().getImplementationVersion();
        out.put("server", Map.of("name", host(), "version", version == null ? "" : version, "started", started, "machine", system.machine()));
        synchronized (this) {
            out.put("health", health);
            out.put("services", services);
        }
        out.put("facets", devices());
        out.put("holds", holds());
        out.put("sync", sync.status());
        out.put("backup", backup.status());
        out.put("copy", copy.status());
        Map<String, Object> calls = stats.snapshot();
        out.put("since", calls.get("since"));
        out.put("tools", calls.get("tools"));
        out.put("recent", calls.get("recent"));
        return out;
    }

    @PostMapping("/dashboard/backup")
    public Map<String, Object> backUp() { return backup.now(); }

    /** The Facets, then the cameras and sensors. */
    private List<Map<String, Object>> devices() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (FacetNetwork.Device d : facets.faces())
            out.add(Map.of("name", d.name(), "kind", "face", "room", text(d.room()),
                    "persona", text(d.personaName()).isEmpty() ? text(d.persona()) : d.personaName(), "asleep", d.asleep()));
        for (FacetNetwork.Device d : facets.devices())
            if (!d.face()) out.add(Map.of("name", d.name(), "kind", text(d.kind()), "room", text(d.room()), "persona", "", "asleep", false));
        return out;
    }

    /** How much is kept, in numbers only. */
    private Map<String, Object> holds() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("people", count("SELECT COUNT(*) FROM people WHERE name IS NOT NULL"));
        m.put("unnamed", count("SELECT COUNT(*) FROM people WHERE name IS NULL"));
        m.put("voices", voices.catalog().stream().filter(v -> v.get("name") != null).count());
        m.put("memories", count("SELECT COUNT(*) FROM memories WHERE kind IS NULL"));
        m.put("own", count("SELECT COUNT(*) FROM memories WHERE kind IN ('moment', 'keep')"));
        m.put("reminders", reminders.waiting());
        m.put("notes", notes.count());
        m.put("songs", music.count());
        m.put("bytes", bytes(db.dir().resolve("facet.db")) + bytes(db.dir().resolve("facet.db-wal")));
        return m;
    }

    private long count(String sql) {
        synchronized (db) {
            try (Statement s = db.conn().createStatement(); ResultSet r = s.executeQuery(sql)) { return r.next() ? r.getLong(1) : 0; }
            catch (SQLException e) { return 0; }
        }
    }

    private static long bytes(Path p) {
        try { return Files.size(p); } catch (java.io.IOException e) { return 0; }
    }

    // ---- health --------------------------------------------------------------------------------------

    private synchronized void check() {
        if (checked != 0 && System.currentTimeMillis() - checked < HEALTH_FOR) return;
        List<Supplier<Map<String, Object>>> parts = List.of(
                this::faceHealth, this::voiceHealth,
                () -> model("Memory by meaning", embedUrl, embedModel, "Memories are found by their words only.",
                        "Set mcp.memory.embed-url and embed-model to a server with an embedding model."),
                () -> model("Room memory", visionUrl, visionModel, "Rooms aren't described or remembered.",
                        "Set mcp.rooms.vision-url and vision-model to a model that takes pictures."),
                this::homeAssistant, this::musicHealth, this::syncHealth,
                () -> key("GIFs", giphyKey, "a Giphy key"), () -> key("Plex", plexToken, "Plex's token"), this::backupHealth);
        var asked = parts.stream().map(p -> CompletableFuture.supplyAsync(p, Thread::startVirtualThread)).toList();
        var up = CompletableFuture.supplyAsync(system::checks, Thread::startVirtualThread);
        health = asked.stream().map(CompletableFuture::join).toList();
        services = up.join();
        checked = System.currentTimeMillis();
    }

    static Map<String, Object> line(String name, String state, String said, String fix) {
        return Map.of("name", name, "state", state, "said", said, "fix", fix);
    }

    private Map<String, Object> faceHealth() {
        return faces.ready() ? line("Faces", "ok", "Knows people by their faces.", "")
                : line("Faces", "bad", "The face models aren't here, so nobody is recognized.",
                "They're fetched when the server starts: restart it while it's online.");
    }

    private Map<String, Object> voiceHealth() {
        return voices.ready() ? line("Voices", "ok", "Knows people by their voices.", "")
                : line("Voices", "off", "The voice helper isn't running.", "Run ./install.sh --voices to add it (about 1.5 GB).");
    }

    /** A model on an OpenAI-style server: whether the server answers and lists it. Doesn't load it. */
    private Map<String, Object> model(String name, String url, String model, String without, String how) {
        if (url.isEmpty()) return line(name, "off", without, how);
        try {
            HttpResponse<String> r = get(url.replaceAll("/+$", "") + "/models", null);
            if (r.statusCode() != 200) return line(name, "bad", "The model server answered " + r.statusCode() + ".", "Check its address in application.yml.");
            JsonNode list = json.readTree(r.body()).path("data");
            for (JsonNode m : list) if (m.path("id").asText().equals(model)) return line(name, "ok", "Uses " + model + ".", "");
            return line(name, "bad", "The model server doesn't list " + (model.isEmpty() ? "a model, none is set" : model) + ".",
                    "Add it there, or set another in application.yml.");
        } catch (Exception e) {
            return line(name, "bad", "The model server isn't answering.", "Start it, or check its address in application.yml.");
        }
    }

    private Map<String, Object> homeAssistant() {
        String at = integrations.haBase();
        if (at.isEmpty()) return line("Home Assistant", "off", "Not connected.", "Connect it on Facet's Integrations page.");
        try {
            int code = get(at + "/api/", integrations.haToken()).statusCode();
            if (code == 200) return line("Home Assistant", "ok", "Connected.", "");
            return code == 401 || code == 403
                    ? line("Home Assistant", "bad", "It refused the token.", "Make a new token there and save it on Facet's Integrations page.")
                    : line("Home Assistant", "bad", "It answered " + code + ".", "Check its address on Facet's Integrations page.");
        } catch (Exception e) {
            return line("Home Assistant", "bad", "It isn't answering.", "Check that it's on, and its address on Facet's Integrations page.");
        }
    }

    private Map<String, Object> musicHealth() {
        if (!music.on()) return line("Music", "off", "No music folder is set.", "Set mcp.music.dir to a folder of songs"
                + (sync.on() ? ", or keep a copy of the other server's below." : "."));
        int n = music.count();
        return n > 0 ? line("Music", "ok", n == 1 ? "1 song." : String.format(java.util.Locale.ROOT, "%,d songs.", n), "")
                : line("Music", "bad", "No songs in the music folder.", "Check mcp.music.dir and folders, and that the folder can be read.");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> syncHealth() {
        Map<String, Object> s = sync.status();
        List<Map<String, Object>> peers = (List<Map<String, Object>>) s.get("peers");
        if (!Boolean.TRUE.equals(s.get("on")) || peers.isEmpty())
            return line("Second server", "off", "This server keeps everything by itself.", "To share with another, set mcp.sync.peers on both.");
        if (System.currentTimeMillis() - started < 120_000 && peers.stream().anyMatch(p -> p.get("lastHeard") == null))
            return line("Second server", "ok", "Looking for it: this server has just started.", "");
        List<String> away = peers.stream().filter(p -> !Boolean.TRUE.equals(p.get("online"))).map(p -> URI.create((String) p.get("url")).getHost()).toList();
        return away.isEmpty() ? line("Second server", "ok", "Sharing people and memories.", "")
                : line("Second server", "bad", String.join(", ", away) + " isn't answering.", "Changes are shared once it's back. Both need the same sync-key.");
    }

    private Map<String, Object> key(String name, Path file, String what) {
        return bytes(file) > 0 ? line(name, "ok", "Has " + what + ".", "")
                : line(name, "off", "Needs " + what + ".", "Put it in " + file + ", then restart.");
    }

    private Map<String, Object> backupHealth() {
        Map<String, Object> b = backup.status();
        if (b.get("error") != null) return line("Backup", "bad", "The last one failed: " + b.get("error"), "Check that " + b.get("dir") + " can be written to.");
        if (!Boolean.TRUE.equals(b.get("daily"))) return line("Backup", "off", "No daily backup.", "Set mcp.backup.keep to how many to keep.");
        return line("Backup", "ok", b.get("last") == null ? "The first one is made a few minutes after starting." : "Made every day.", "");
    }

    private HttpResponse<String> get(String url, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4)).GET();
        if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String host() {
        try { return java.net.InetAddress.getLocalHost().getHostName(); } catch (java.net.UnknownHostException e) { return ""; }
    }

    private static String text(String s) { return s == null ? "" : s; }
}
