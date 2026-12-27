package facet.mcp.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Copies of the songs the other server (mcp.sync.peers) has, so this one can play them when that one is
 * away. Off until switched on: GET /music/copy says how it's going, POST /music/copy {"on", "gb"} sets
 * it (both need the admin key). Every few minutes the peer is asked for its own songs (GET /sync/music,
 * with the sync key): new and changed ones are fetched, and the ones it no longer has go. They keep
 * their path, and so their id: a face can go on with its list on either server. Nothing on the peer is
 * ever changed, and copies aren't copied on.
 *
 * Nothing is removed when a peer is away, can't read its music folder, or lists none at all (a disk
 * that isn't mounted looks like that). Switching it off removes the copies.
 */
@RestController
public class MusicCopy {

    private static final Logger log = LoggerFactory.getLogger(MusicCopy.class);
    private static final String DOC = "music-copy";
    static final long GB = 1_000_000_000L, SPARE = 2 * GB;      // SPARE: left free on the disk
    static final int USUAL_GB = 5, MOST_GB = 1000;

    /** What's saved. Public fields for Jackson. */
    public static class Saved { public boolean on; public int gb = USUAL_GB; }

    private record Theirs(String peer, String id, String path, long size, long modified) {}

    private final Sync sync;
    private final MusicController music;
    private final Db db;
    private final Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(4)).build();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "music-copy"); t.setDaemon(true); return t; });
    private volatile Saved saved = new Saved();
    private volatile boolean busy;
    private volatile int toGo, tooMuch;          // still to fetch in this pass; left out by the size limit
    private volatile String problem;             // what kept the last pass from finishing; null: nothing
    private String trouble;                      // the same for the pass that's running
    private volatile Long checked;               // when the peer was last asked and answered

    public MusicCopy(Sync sync, MusicController music, @Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this.sync = sync;
        this.music = music;
        this.db = Db.at(dataDir);
        this.dir = music.copies();
        try {
            String text = db.doc(DOC);
            if (text != null) saved = json.readValue(text, Saved.class);
        } catch (IOException e) { log.warn("Couldn't read the music copy's settings: {}", e.getMessage()); }
    }

    @PostConstruct
    void start() { if (sync.on()) worker.scheduleWithFixedDelay(this::pass, 40, 300, TimeUnit.SECONDS); }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    @GetMapping("/music/copy")
    public Map<String, Object> status() {
        long bytes = 0;
        int songs = 0;
        for (Path p : copies()) try { bytes += Files.size(p); songs++; } catch (IOException ignored) { /* just gone */ }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", sync.on());           // there's another server to copy from
        m.put("on", saved.on);
        m.put("gb", saved.gb);
        m.put("songs", songs);
        m.put("bytes", bytes);
        m.put("busy", busy);
        m.put("toGo", toGo);
        m.put("tooMuch", tooMuch);
        m.put("problem", problem);
        m.put("checked", checked);
        return m;
    }

    @PostMapping("/music/copy")
    public ResponseEntity<Map<String, Object>> set(@RequestBody Map<String, Object> b) {
        Saved s = new Saved();
        s.on = b.get("on") instanceof Boolean on ? on : saved.on;
        s.gb = b.get("gb") instanceof Number n ? n.intValue() : saved.gb;
        if (s.gb < 1 || s.gb > MOST_GB) return ResponseEntity.badRequest().body(Map.of("said", "The limit is 1 to " + MOST_GB + " GB."));
        if (s.on && !sync.on()) return ResponseEntity.badRequest().body(Map.of("said", "There's no other server to copy from: set mcp.sync.peers first."));
        synchronized (db) {
            try { db.putDoc(DOC, json.writeValueAsString(s)); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            saved = s;
        }
        busy = true;                             // from now on, as far as anyone looking is concerned
        try { worker.execute(this::pass); } catch (RejectedExecutionException ignored) { /* shutting down */ }
        return ResponseEntity.ok(status());
    }

    /** One look at the peers' songs, and whatever it takes to have the same here. */
    synchronized void pass() {
        try {
            busy = true;
            trouble = null;
            if (saved.on) copy(); else { tooMuch = 0; checked = null; if (Files.exists(dir)) keepOnly(Set.of()); }
        } catch (Exception e) {
            trouble = "Couldn't copy: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("Music copy: {}", e.toString());
        } finally {
            problem = trouble;
            busy = false;
            toGo = 0;
            music.rescan();
        }
    }

    private void copy() throws Exception {
        Map<String, Theirs> all = new LinkedHashMap<>();         // by id; the first peer that has a song
        boolean sure = true;                                     // every peer said what it has
        for (String peer : sync.peers()) {
            try {
                HttpResponse<String> r = http.send(sync.ask(peer + "/sync/music").timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 404) { sure = false; trouble = host(peer) + " has no music to copy, or needs a newer facet-mcp."; continue; }
                if (r.statusCode() != 200) { sure = false; trouble = host(peer) + (r.statusCode() == 503 ? " can't read its music folder." : " answered " + r.statusCode() + "."); continue; }
                JsonNode list = json.readTree(r.body());
                if (list.isEmpty()) { sure = false; trouble = host(peer) + " lists no songs."; }
                for (JsonNode s : list)
                    all.putIfAbsent(s.path("id").asText(), new Theirs(peer, s.path("id").asText(), s.path("path").asText(), s.path("size").asLong(), s.path("modified").asLong()));
            } catch (InterruptedException e) { throw e; }
            catch (Exception e) { sure = false; trouble = host(peer) + " isn't answering. The copies here can be played meanwhile."; }
        }
        if (sure) checked = System.currentTimeMillis();
        Set<String> mine = music.ownIds();
        List<Theirs> want = new ArrayList<>();
        Set<Path> keep = new HashSet<>();
        long room = saved.gb * GB;
        int over = 0;
        for (Theirs s : all.values().stream().sorted(Comparator.comparing(Theirs::path)).toList()) {
            Path to = place(s);
            if (to == null || mine.contains(s.id())) continue;
            if (s.size() > room) { over++; continue; }
            room -= s.size();
            keep.add(to);
            if (!same(to, s)) want.add(s);
        }
        tooMuch = over;
        if (sure) keepOnly(keep);                                // first, to make room
        else if (all.isEmpty()) return;
        int got = 0;
        toGo = want.size();
        for (Theirs s : want) {
            if (!saved.on) return;                               // switched off meanwhile: its own pass comes next
            if (dir(true).toFile().getUsableSpace() < s.size() + SPARE) { trouble = "This disk is nearly full: the rest isn't copied."; break; }
            if (fetch(s)) got++;
            else trouble = "Some songs didn't come over. They're tried again in a few minutes.";
            toGo--;
            if (got % 10 == 1) music.rescan();                   // playable as they come
        }
        if (got > 0) log.info("Copied {} songs from {}", got, sync.peers());
    }

    private boolean fetch(Theirs s) throws InterruptedException {
        Path part = null;
        try {
            Path to = place(s);
            part = Files.createTempFile(dir(true), "song-", ".part");
            HttpResponse<Path> r = http.send(HttpRequest.newBuilder(URI.create(s.peer() + "/music/file/" + s.id())).timeout(Duration.ofMinutes(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofFile(part));
            if (r.statusCode() != 200 || Files.size(part) != s.size()) return false;
            Files.createDirectories(to.getParent());
            Files.setLastModifiedTime(part, FileTime.fromMillis(s.modified()));
            Files.move(part, to, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            log.info("Couldn't copy {}: {}", s.path(), e.toString());
            return false;
        } finally {
            if (part != null) try { Files.deleteIfExists(part); } catch (IOException ignored) { }
        }
    }

    /** Where a song goes here; null for a path that isn't a song's, leads out of the folder, or doesn't match its id. */
    private Path place(Theirs s) {
        try {
            Path to = dir.resolve(s.path()).normalize();
            return to.startsWith(dir) && !to.equals(dir) && MusicController.plays(to) && s.size() > 0 && s.size() <= MusicController.MAX_BYTES
                    && MusicController.id(dir.relativize(to).toString()).equals(s.id()) ? to : null;
        } catch (InvalidPathException e) { return null; }
    }

    private static boolean same(Path p, Theirs s) {
        try { return Files.size(p) == s.size() && Files.getLastModifiedTime(p).toMillis() == s.modified(); }
        catch (IOException e) { return false; }
    }

    private Path dir(boolean make) throws IOException { if (make) Files.createDirectories(dir); return dir; }

    private List<Path> copies() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && MusicController.plays(p)).toList();
        } catch (IOException | UncheckedIOException e) { return List.of(); }
    }

    /** Removes everything else from the copies' folder, and the folders that leaves empty. */
    private void keepOnly(Set<Path> keep) throws IOException {
        if (!Files.isDirectory(dir)) return;
        List<Path> all;
        try (Stream<Path> s = Files.walk(dir)) { all = s.sorted(Comparator.reverseOrder()).toList(); }     // what's inside before its folder
        for (Path p : all) {
            if (keep.contains(p)) continue;
            if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(p);
            else try (Stream<Path> in = Files.list(p)) { if (in.findAny().isEmpty()) Files.delete(p); }
        }
    }

    private static String host(String url) {
        String h = URI.create(url).getHost();
        return h == null ? url : h;
    }
}
