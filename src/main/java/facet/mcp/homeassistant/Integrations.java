package facet.mcp.homeassistant;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * The services this server connects to for everyone, set from the Facet app's Settings →
 * Integrations (so each house brings its own): for now Home Assistant, by its address and a
 * long-lived access token. Kept in integrations.json in the data folder (owner-only: it holds the
 * token; now a document in the database, Db). Until something is saved there, mcp.homeassistant.url and its token file are used, so a
 * server set up by hand keeps working.
 *
 * Home Assistant gives two things: its MCP tools (HomeAssistantProxy, at <address>/api/mcp, when
 * its "Model Context Protocol Server" integration is on), and its cameras, through the plain REST
 * API. A camera is only offered to the personas once it is picked in Settings, with a room
 * (CameraTool lists the picked ones).
 */
@Component
public class Integrations {

    private static final Logger log = LoggerFactory.getLogger(Integrations.class);
    static final Pattern ENTITY = Pattern.compile("camera\\.[a-z0-9_]{1,80}");
    static final Pattern SENSOR = Pattern.compile("binary_sensor\\.[a-z0-9_]{1,80}");
    static final java.util.Set<String> MOTION = java.util.Set.of("motion", "occupancy", "presence", "moving");
    static final int MAX_BYTES = 6 * 1024 * 1024;

    /** A Home Assistant camera picked for the personas: its entity, the name they use, its room. */
    public record Cam(String entity, String name, String room) {}

    /** A motion (or occupancy) sensor picked to say when someone comes into a room. */
    public record Sensor(String entity, String name, String room) {}

    /** What's saved. Public fields for Jackson. */
    public static class Ha {
        public String url = "";
        public String token = "";
        public List<Cam> cameras = new ArrayList<>();
        public List<Sensor> sensors = new ArrayList<>();
    }
    public static class Saved {
        public Ha homeassistant;
    }

    private final Path file;                  // null: nothing saved (tests)
    private final String configUrl;
    private final Path tokenFile;
    private final ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(6)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();
    private Saved saved = new Saved();

    @Autowired
    public Integrations(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                        @Value("${mcp.homeassistant.url:}") String configUrl,
                        @Value("${mcp.homeassistant.token-file:${mcp.config-dir:${user.home}/.config/facet-mcp}/ha-token}") String tokenFile) {
        this.file = dataDir == null ? null : Path.of(dataDir, "integrations.json");
        this.configUrl = configUrl == null ? "" : configUrl.strip();
        this.tokenFile = Path.of(tokenFile);
        if (file != null) {                      // a document in the database (owner-only), once a file
            try {
                String text = facet.mcp.hub.JsonFile.text(file);
                if (text != null) saved = json.readValue(text, Saved.class);
            } catch (IOException e) { log.warn("Couldn't read {}: {}", file.getFileName(), e.getMessage()); }
        }
    }

    /** Called after Home Assistant's address or token changes (HomeAssistantProxy reconnects). */
    public void onChange(Runnable r) { listeners.add(r); }

    // ---- Home Assistant --------------------------------------------------------------------------

    /** "https://ha.example:8123" from what was typed or configured ("…/api/mcp" and slashes trimmed). */
    static String base(String url) {
        String u = url == null ? "" : url.strip();
        u = u.replaceAll("/+$", "");
        if (u.endsWith("/api/mcp")) u = u.substring(0, u.length() - "/api/mcp".length());
        if (u.endsWith("/api")) u = u.substring(0, u.length() - "/api".length());
        return u.replaceAll("/+$", "");
    }

    /** Where Home Assistant is, "" when it isn't connected. */
    public synchronized String haBase() {
        return saved.homeassistant != null ? base(saved.homeassistant.url) : base(configUrl);
    }

    public String haMcpUrl() {
        String b = haBase();
        return b.isEmpty() ? "" : b + "/api/mcp";
    }

    /** The token: the one saved from Settings, else the server's token file. */
    public synchronized String haToken() {
        if (saved.homeassistant != null && !saved.homeassistant.token.isBlank()) return saved.homeassistant.token.strip();
        try { return Files.readString(tokenFile).strip(); } catch (IOException e) { return ""; }
    }

    /** Where the connection came from: "settings" (the app), "server" (application.yml), or "". */
    public synchronized String haFrom() {
        if (haBase().isEmpty()) return "";
        return saved.homeassistant != null ? "settings" : "server";
    }

    public synchronized List<Cam> haCameras() {
        return saved.homeassistant == null ? List.of() : List.copyOf(saved.homeassistant.cameras);
    }

    /** Connects (or, with an empty address, disconnects). A blank token keeps the one there is. */
    public String setHa(String url, String token) {
        String b = base(url);
        if (!b.isEmpty()) {
            URI u;
            try { u = URI.create(b); } catch (IllegalArgumentException e) { return "That isn't a web address."; }
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!(scheme.equals("http") || scheme.equals("https")) || u.getHost() == null)
                return "The address must start with http:// or https://, e.g. http://homeassistant.local:8123.";
        }
        synchronized (this) {
            Ha ha = saved.homeassistant != null ? saved.homeassistant : new Ha();
            if (saved.homeassistant == null) ha.token = "";      // the server's token file stays the fallback
            ha.url = b;
            if (token != null && !token.isBlank()) ha.token = token.strip();
            if (b.isEmpty()) { ha.token = ""; }
            saved.homeassistant = ha;
            save();
        }
        listeners.forEach(Runnable::run);
        if (b.isEmpty()) return "Home Assistant is disconnected.";
        return test();
    }

    /** Whether Home Assistant answers with this token, in words. */
    public String test() {
        String b = haBase();
        if (b.isEmpty()) return "Home Assistant isn't connected.";
        if (haToken().isEmpty()) return "Home Assistant needs a long-lived access token (your profile in Home Assistant → Security).";
        try {
            HttpResponse<String> r = http.send(get(b + "/api/").build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 401 || r.statusCode() == 403) return "Home Assistant refused the token.";
            if (r.statusCode() != 200) return "Home Assistant answered " + r.statusCode() + ".";
            return "Connected to Home Assistant.";
        } catch (Exception e) {
            return "Couldn't reach Home Assistant at " + b + " (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ").";
        }
    }

    /** Every camera Home Assistant has: entity, name, state, and whether it's picked (with its name and room). */
    public List<Map<String, Object>> haAllCameras() throws IOException, InterruptedException {
        String b = haBase();
        if (b.isEmpty()) throw new IOException("Home Assistant isn't connected");
        HttpResponse<String> r = http.send(get(b + "/api/states").build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("Home Assistant answered " + r.statusCode());
        List<Cam> picked = haCameras();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode s : json.readTree(r.body())) {
            String id = s.path("entity_id").asText();
            if (!ENTITY.matcher(id).matches()) continue;
            String friendly = s.path("attributes").path("friendly_name").asText(id);
            Cam c = picked.stream().filter(p -> p.entity().equals(id)).findFirst().orElse(null);
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("entity", id);
            m.put("friendly", friendly);
            m.put("state", s.path("state").asText());
            m.put("on", c != null);
            m.put("name", c != null ? c.name() : friendly);
            m.put("room", c != null ? c.room() : "");
            out.add(m);
        }
        out.sort(java.util.Comparator.comparing(m -> String.valueOf(m.get("friendly")).toLowerCase(Locale.ROOT)));
        return out;
    }

    public synchronized List<Sensor> haSensors() {
        return saved.homeassistant == null || saved.homeassistant.sensors == null ? List.of() : List.copyOf(saved.homeassistant.sensors);
    }

    /** Every motion, occupancy or presence sensor Home Assistant has, and which are picked (with their room). */
    public List<Map<String, Object>> haAllSensors() throws IOException, InterruptedException {
        String b = haBase();
        if (b.isEmpty()) throw new IOException("Home Assistant isn't connected");
        HttpResponse<String> r = http.send(get(b + "/api/states").build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("Home Assistant answered " + r.statusCode());
        List<Sensor> picked = haSensors();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode s : json.readTree(r.body())) {
            String id = s.path("entity_id").asText();
            if (!SENSOR.matcher(id).matches() || !MOTION.contains(s.path("attributes").path("device_class").asText())) continue;
            String friendly = s.path("attributes").path("friendly_name").asText(id);
            Sensor c = picked.stream().filter(p -> p.entity().equals(id)).findFirst().orElse(null);
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("entity", id);
            m.put("friendly", friendly);
            m.put("state", s.path("state").asText());
            m.put("on", c != null);
            m.put("room", c != null ? c.room() : "");
            out.add(m);
        }
        out.sort(java.util.Comparator.comparing(m -> String.valueOf(m.get("friendly")).toLowerCase(Locale.ROOT)));
        return out;
    }

    /** Picks a motion sensor for a room (on, with a room) or takes it away. */
    public synchronized String setHaSensor(String entity, boolean on, String name, String room) {
        if (entity == null || !SENSOR.matcher(entity).matches()) return "That isn't a sensor entity (binary_sensor.something).";
        String rm = room == null ? "" : room.strip();
        if (on && rm.isEmpty()) return "Say which room it's in.";
        if (rm.length() > 40) rm = rm.substring(0, 40);
        if (saved.homeassistant == null) {
            saved.homeassistant = new Ha();
            saved.homeassistant.url = base(configUrl);
        }
        if (saved.homeassistant.sensors == null) saved.homeassistant.sensors = new ArrayList<>();
        List<Sensor> list = saved.homeassistant.sensors;
        list.removeIf(c -> c.entity().equals(entity));
        String n = name == null || name.isBlank() ? entity.substring("binary_sensor.".length()).replace('_', ' ') : name.strip();
        if (on) list.add(new Sensor(entity, n, rm));
        save();
        return on ? "Movement on \"" + n + "\" now means someone is in the " + rm + "." : "\"" + n + "\" is off the list.";
    }

    /** A picked sensor's state ("on", "off", "unavailable"), or "" when Home Assistant can't be asked. */
    public String haState(String entity) {
        String b = haBase();
        if (b.isEmpty() || haToken().isEmpty()) return "";
        try {
            HttpResponse<String> r = http.send(get(b + "/api/states/" + entity).build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? json.readTree(r.body()).path("state").asText("") : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** Picks a camera for the personas (on) or takes it away. */
    public synchronized String setHaCamera(String entity, boolean on, String name, String room) {
        if (entity == null || !ENTITY.matcher(entity).matches()) return "That isn't a camera entity (camera.something).";
        if (saved.homeassistant == null) {                     // connected from the server's config: keep using it
            saved.homeassistant = new Ha();
            saved.homeassistant.url = base(configUrl);
        }
        List<Cam> list = saved.homeassistant.cameras;
        list.removeIf(c -> c.entity().equals(entity));
        String n = name == null || name.isBlank() ? entity.substring("camera.".length()).replace('_', ' ') : name.strip();
        if (n.length() > 40) n = n.substring(0, 40);
        String rm = room == null ? "" : room.strip();
        if (rm.length() > 40) rm = rm.substring(0, 40);
        if (on) list.add(new Cam(entity, n, rm));
        save();
        return on ? "The personas can look through \"" + n + "\"." : "\"" + n + "\" is off the personas' list.";
    }

    /** One picture from a picked camera. */
    public byte[] haSnapshot(String entity) throws IOException, InterruptedException {
        if (haCameras().stream().noneMatch(c -> c.entity().equals(entity))) throw new IOException("that camera isn't picked");
        HttpResponse<InputStream> r = http.send(get(haBase() + "/api/camera_proxy/" + entity).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) throw new IOException("Home Assistant answered " + r.statusCode());
            byte[] b = in.readNBytes(MAX_BYTES + 1);
            if (b.length > MAX_BYTES) throw new IOException("the picture is too big");
            return b;
        }
    }

    private HttpRequest.Builder get(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer " + haToken()).GET();
    }

    private void save() {
        if (file == null) return;
        try {
            facet.mcp.hub.JsonFile.writeText(file, json.writeValueAsString(saved));
        } catch (IOException e) {
            log.warn("Couldn't save {}: {}", file.getFileName(), e.getMessage());
        }
    }
}
