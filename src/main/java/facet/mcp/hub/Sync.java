package facet.mcp.hub;

import facet.mcp.tools.FaceIndex;
import facet.mcp.tools.FacetNetwork;
import facet.mcp.tools.FacetTool;
import facet.mcp.tools.ReminderTool;
import facet.mcp.tools.VoiceIndex;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Peer sync: tool servers that list each other (mcp.sync.peers) keep one People catalog (faces and
 * their pictures, voices and their recordings), one set of memories, reminders and held messages
 * while they can reach each other. Each pulls the other's changes every minute
 * (GET /sync/changes?since=, with the shared key from mcp.sync.key-file in X-Sync-Key).
 *
 * Nothing in the tools changes for it: each minute the tables and documents are read and compared
 * with what was seen last (sync_meta: a hash per row), which gives every row a global id (uid), the
 * server it began on (origin), when it last changed (updated) and a running number (seq: what a
 * peer asks "since"). A row that went leaves a marker (sync_gone), so deletions travel too. The
 * newer change wins. Memories travel without their vectors: each server embeds with its own model.
 *
 * Reminders and held messages are said once: by the server they were left on while it's online and
 * has a Facet for them (othersTurn), else by whichever server can.
 *
 * What the rooms look like (RoomMemory) is shared too, with which cameras are switched on for it; the
 * server a camera was switched on at does the looking while it's online (othersLook), else its peer.
 *
 * Cameras, integrations and endpoint keys stay each server's own.
 */
@Service
public class Sync {

    private static final Logger log = LoggerFactory.getLogger(Sync.class);
    private static volatile Sync current;

    /** The running sync, or null when this server has no peers (and in tests that don't make one). */
    public static Sync current() { return current; }

    /** Parents before their children: a picture needs its person, a recording its voice. */
    static final List<String> KINDS = List.of("person", "voice", "memory", "reminder", "message", "shot", "clip",
            "roomcam", "roomthing", "notface");
    static final Duration PEER_FRESH = Duration.ofMinutes(3);
    static final int PAGE_ITEMS = 200;
    static final long PAGE_BYTES = 8L << 20;
    private static final String REMINDERS = "reminders.json", MESSAGES = "facet-messages.json";

    private final Db db;
    private final FaceIndex faces;
    private final VoiceIndex voices;
    private final ReminderTool reminders;
    private final FacetTool facets;
    private final FacetNetwork net;
    private final List<String> peers;
    private final byte[] key;                 // null: off
    private final String node;
    private final ObjectMapper json = new ObjectMapper();
    private final ObjectMapper canon = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();

    /** A peer as last heard: its address, when, and the faces it has (who can say a reminder). */
    record Peer(String url, long seen, List<Map<String, String>> faces) {}
    private final Map<String, Peer> byNode = new ConcurrentHashMap<>();
    private final Map<String, String> lastError = new ConcurrentHashMap<>();   // by url
    private Map<String, Map<String, Map<String, Object>>> snapshot = Map.of();   // kind -> key -> payload
    private ScheduledExecutorService timer;

    record Meta(String kind, String key, String uid, String origin, long updated, long seq, String hash) {}

    @Autowired
    public Sync(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                @Value("${mcp.sync.peers:}") String peers,
                @Value("${mcp.sync.key-file:${mcp.config-dir:${user.home}/.config/facet-mcp}/sync-key}") String keyFile,
                FaceIndex faces, VoiceIndex voices, ReminderTool reminders, FacetTool facets, FacetNetwork net) {
        this(dataDir, Arrays.stream(peers == null ? new String[0] : peers.split("[,\\s]+")).map(String::strip)
                        .filter(s -> !s.isEmpty()).map(s -> s.replaceAll("/+$", "")).toList(),
                peers == null || peers.isBlank() ? null : ToolHubConfig.loadOrCreateKey(Path.of(keyFile)),
                faces, voices, reminders, facets, net);
    }

    /** Tests: any of the tools may be null (that kind is left alone). */
    public Sync(String dataDir, List<String> peers, String key, FaceIndex faces, VoiceIndex voices,
                ReminderTool reminders, FacetTool facets, FacetNetwork net) {
        this.db = Db.at(dataDir);
        this.faces = faces;
        this.voices = voices;
        this.reminders = reminders;
        this.facets = facets;
        this.net = net;
        this.peers = List.copyOf(peers);
        this.key = key == null ? null : key.getBytes(StandardCharsets.UTF_8);
        synchronized (db) {
            try (var st = db.conn().createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS sync_meta (kind TEXT NOT NULL, key TEXT NOT NULL, uid TEXT NOT NULL, "
                        + "origin TEXT NOT NULL, updated INTEGER NOT NULL, seq INTEGER NOT NULL, hash TEXT NOT NULL, PRIMARY KEY (kind, key))");
                st.execute("CREATE UNIQUE INDEX IF NOT EXISTS sync_meta_uid ON sync_meta (kind, uid)");
                st.execute("CREATE INDEX IF NOT EXISTS sync_meta_seq ON sync_meta (seq)");
                st.execute("CREATE TABLE IF NOT EXISTS sync_gone (kind TEXT NOT NULL, uid TEXT NOT NULL, at INTEGER NOT NULL, "
                        + "seq INTEGER NOT NULL, PRIMARY KEY (kind, uid))");
                st.execute("CREATE TABLE IF NOT EXISTS sync_peers (url TEXT PRIMARY KEY, node TEXT, cursor INTEGER NOT NULL DEFAULT 0)");
                st.execute("CREATE TABLE IF NOT EXISTS sync_state (k TEXT PRIMARY KEY, v TEXT)");
            } catch (SQLException e) {
                throw new IllegalStateException("Can't make the sync tables: " + e.getMessage(), e);
            }
            String n = state("node");
            if (n == null) { n = UUID.randomUUID().toString(); state("node", n); }
            this.node = n;
        }
    }

    public boolean on() { return key != null && !peers.isEmpty(); }

    public String node() { return node; }

    List<String> peers() { return peers; }

    /** A request to a peer, with the shared key. Only for the addresses in peers(). */
    HttpRequest.Builder ask(String url) {
        return HttpRequest.newBuilder(URI.create(url)).header("X-Sync-Key", new String(key, StandardCharsets.UTF_8)).GET();
    }

    @PostConstruct
    void start() {
        if (!on()) return;
        current = this;
        timer = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "peer-sync"); t.setDaemon(true); return t; });
        timer.scheduleWithFixedDelay(this::tick, 15 + ThreadLocalRandom.current().nextInt(30), 60, TimeUnit.SECONDS);
        log.info("Peer sync with {}", peers);
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
        if (current == this) current = null;
    }

    void tick() {
        try {
            scan();
            for (String p : peers) pull(p);
        } catch (Exception e) {
            log.warn("Peer sync: {}", e.toString());
        }
    }

    public boolean keyOk(String got) {
        return key != null && got != null && MessageDigest.isEqual(key, got.strip().getBytes(StandardCharsets.UTF_8));
    }

    // ---- who says it -------------------------------------------------------------------------------

    /**
     * Whether a reminder or held message is a peer's to deliver: it was left there, that server was
     * heard within PEER_FRESH, and it has a face for it (one in that place; any face when where is
     * empty). A row the sync hasn't seen yet is this server's own.
     */
    public boolean othersTurn(String kind, String key, String where) {
        Peer p = originPeer(kind, key);
        return p != null && serves(p.faces(), where);
    }

    /** Whether a peer that's online does this camera's looks for the room memory: it was switched on there. */
    public boolean othersLook(String camera) { return originPeer("roomcam", camera) != null; }

    /** The peer a row began on, when it was heard within PEER_FRESH; null when that's this server, or it's away. */
    private Peer originPeer(String kind, String key) {
        if (byNode.isEmpty()) return null;
        String origin;
        synchronized (db) {
            origin = one("SELECT origin FROM sync_meta WHERE kind = ? AND key = ?", kind, key);
        }
        if (origin == null || origin.equals(node)) return null;
        Peer p = byNode.get(origin);
        return p == null || System.currentTimeMillis() - p.seen() > PEER_FRESH.toMillis() ? null : p;
    }

    static boolean serves(List<Map<String, String>> faces, String where) {
        if (where == null || where.isBlank()) return !faces.isEmpty();
        String w = FacetNetwork.norm(where);
        for (Map<String, String> f : faces)
            for (String k : List.of("room", "persona", "personaName", "name"))
                if (!w.isEmpty() && w.equals(FacetNetwork.norm(f.get(k)))) return true;
        return false;
    }

    /** A held message's identity: who it's for and from, what it says, and when it was left. */
    public static String messageKey(String to, String from, String message, long at) {
        return sha(to + "\n" + from + "\n" + message + "\n" + at).substring(0, 24);
    }

    private List<Map<String, String>> myFaces() {
        if (net == null) return List.of();
        List<Map<String, String>> out = new ArrayList<>();
        for (FacetNetwork.Device d : net.devices()) {
            if (!d.face()) continue;
            Map<String, String> m = new LinkedHashMap<>();
            m.put("name", nz(d.name())); m.put("room", nz(d.room()));
            m.put("persona", nz(d.persona())); m.put("personaName", nz(d.personaName()));
            out.add(m);
        }
        return out;
    }

    // ---- what changed here -------------------------------------------------------------------------

    /** Reads every kind and notes what's new, changed or gone since the last look. */
    public synchronized void scan() {
        Map<String, Map<String, Map<String, Object>>> snap = new HashMap<>();
        synchronized (db) {
            for (String kind : KINDS) {
                if (!kept(kind)) continue;
                Map<String, Map<String, Object>> rows = rows(kind);
                diff(kind, rows);
                snap.put(kind, rows);
            }
        }
        snapshot = snap;
    }

    private boolean kept(String kind) {
        return switch (kind) {
            case "person", "shot" -> faces != null;
            case "voice", "clip" -> voices != null;
            case "reminder" -> reminders != null;
            case "message" -> facets != null;
            default -> true;
        };
    }

    /** Each row of a kind as the payload a peer gets: no local ids, a parent by its uid. Hold db. */
    private Map<String, Map<String, Object>> rows(String kind) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        switch (kind) {
            case "person" -> each("SELECT id, name, first, last, seen FROM people ORDER BY id", r -> {
                Map<String, Object> p = new TreeMap<>();
                p.put("name", r.getString(2)); p.put("first", r.getLong(3)); p.put("last", r.getLong(4)); p.put("seen", r.getLong(5));
                out.put(String.valueOf(r.getInt(1)), p);
            });
            case "shot" -> {
                Map<String, String> owners = uids("person");
                each("SELECT s.person, s.file, s.at, s.px, s.src, s.v, "
                        + "(SELECT f.jpeg FROM face_images f WHERE f.person = s.person AND f.file = s.file AND s.file > 0) "
                        + "FROM shots s ORDER BY s.id", r -> {
                    String owner = owners.get(String.valueOf(r.getInt(1)));
                    if (owner == null) return;
                    Map<String, Object> p = new TreeMap<>();
                    p.put("person", owner); p.put("at", r.getLong(3)); p.put("px", r.getLong(4)); p.put("src", r.getString(5));
                    p.put("v", b64(r.getBytes(6))); p.put("jpeg", b64(r.getBytes(7)));
                    out.put(shotKey(r.getInt(1), r.getInt(2), r.getLong(3), r.getLong(4)), p);
                });
            }
            case "voice" -> each("SELECT id, name, first, last, heard, with_name, with_count FROM voices ORDER BY id", r -> {
                Map<String, Object> p = new TreeMap<>();
                p.put("name", r.getString(2)); p.put("first", r.getLong(3)); p.put("last", r.getLong(4)); p.put("heard", r.getLong(5));
                p.put("withName", r.getString(6)); p.put("withCount", r.getLong(7));
                out.put(String.valueOf(r.getInt(1)), p);
            });
            case "clip" -> {
                Map<String, String> owners = uids("voice");
                each("SELECT id, voice, at, src, secs, v, wav FROM voice_clips ORDER BY id", r -> {
                    String owner = owners.get(String.valueOf(r.getInt(2)));
                    if (owner == null) return;
                    Map<String, Object> p = new TreeMap<>();
                    p.put("voice", owner); p.put("at", r.getLong(3)); p.put("src", r.getString(4)); p.put("secs", r.getDouble(5));
                    p.put("v", b64(r.getBytes(6))); p.put("wav", b64(r.getBytes(7)));
                    out.put(String.valueOf(r.getInt(1)), p);
                });
            }
            case "memory" -> each("SELECT id, text, persona, created, about, kind, place FROM memories ORDER BY id", r -> {
                Map<String, Object> p = new TreeMap<>();
                p.put("text", r.getString(2)); p.put("persona", r.getString(3)); p.put("created", r.getString(4)); p.put("about", r.getString(5));
                if (r.getString(6) != null) p.put("kind", r.getString(6));      // only when set: an older peer hasn't got them
                if (r.getString(7) != null) p.put("place", r.getString(7));
                out.put(String.valueOf(r.getInt(1)), p);
            });
            case "reminder" -> {
                for (JsonNode el : array(db.doc(REMINDERS))) {
                    Map<String, Object> p = asMap(el);
                    Object id = p.remove("id");
                    if (id != null) out.put(String.valueOf(id), p);
                }
            }
            case "message" -> {
                for (JsonNode el : array(db.doc(MESSAGES))) out.put(messageKey(el), asMap(el));
            }
            case "notface" -> each("SELECT id, at, src, v, jpeg FROM not_faces ORDER BY id", r -> {
                Map<String, Object> p = new TreeMap<>();
                p.put("at", r.getLong(2)); p.put("src", r.getString(3)); p.put("v", b64(r.getBytes(4))); p.put("jpeg", b64(r.getBytes(5)));
                out.put(String.valueOf(r.getInt(1)), p);
            });
            case "roomcam" -> each("SELECT camera, room, at, summary, epoch FROM room_cams ORDER BY camera", r -> {   // its note is this server's own
                Map<String, Object> p = new TreeMap<>();
                p.put("camera", r.getString(1)); p.put("room", r.getString(2)); p.put("at", r.getLong(3));
                p.put("summary", r.getString(4)); p.put("epoch", r.getLong(5));
                out.put(r.getString(1), p);
            });
            case "roomthing" -> each("SELECT id, camera, names, place, look, box, first, last, seen, epoch FROM room_things ORDER BY id", r -> {
                Map<String, Object> p = new TreeMap<>();
                p.put("camera", r.getString(2)); p.put("names", r.getString(3)); p.put("place", r.getString(4)); p.put("look", r.getString(5));
                p.put("box", r.getString(6)); p.put("first", r.getLong(7)); p.put("last", r.getLong(8)); p.put("seen", r.getLong(9)); p.put("epoch", r.getLong(10));
                out.put(String.valueOf(r.getLong(1)), p);
            });
            default -> { }
        }
        return out;
    }

    private void diff(String kind, Map<String, Map<String, Object>> rows) {
        Map<String, Meta> have = new HashMap<>();
        for (Meta m : metas("WHERE kind = ?", kind)) have.put(m.key(), m);
        long now = System.currentTimeMillis();
        for (var e : rows.entrySet()) {
            String h = hash(e.getValue());
            Meta m = have.remove(e.getKey());
            if (m == null) {
                exec("INSERT INTO sync_meta (kind, key, uid, origin, updated, seq, hash) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        // a camera is the same one on both servers, even when each switched it on
                        kind, e.getKey(), kind.equals("roomcam") ? e.getKey().toLowerCase(java.util.Locale.ROOT) : UUID.randomUUID().toString(), node, now, nextSeq(), h);
            } else if (!m.hash().equals(h)) {
                exec("UPDATE sync_meta SET updated = ?, seq = ?, hash = ? WHERE kind = ? AND key = ?", now, nextSeq(), h, kind, e.getKey());
            }
        }
        for (Meta m : have.values()) {
            exec("DELETE FROM sync_meta WHERE kind = ? AND key = ?", kind, m.key());
            gone(kind, m.uid(), now);
        }
    }

    // ---- what a peer asks for ------------------------------------------------------------------------

    /** The changes after since, in order: at most PAGE_ITEMS (or PAGE_BYTES); "more" when there are others. */
    public synchronized Map<String, Object> changes(long since) {
        scan();
        List<Object[]> rows = new ArrayList<>();
        synchronized (db) {
            each("SELECT 0, kind, key, uid, origin, updated, seq FROM sync_meta WHERE seq > ? "
                    + "UNION ALL SELECT 1, kind, NULL, uid, NULL, at, seq FROM sync_gone WHERE seq > ? ORDER BY 7 LIMIT ?",
                    r -> rows.add(new Object[]{r.getInt(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6), r.getLong(7)}),
                    since, since, PAGE_ITEMS + 1);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        long next = since, bytes = 0;
        boolean more = rows.size() > PAGE_ITEMS;
        for (int i = 0; i < Math.min(rows.size(), PAGE_ITEMS); i++) {
            Object[] r = rows.get(i);
            Map<String, Object> it = new LinkedHashMap<>();
            it.put("kind", r[1]); it.put("uid", r[3]); it.put("updated", r[5]); it.put("seq", r[6]);
            if ((int) r[0] == 1) {
                it.put("gone", true);
            } else {
                Map<String, Object> data = snapshot.getOrDefault((String) r[1], Map.of()).get((String) r[2]);
                if (data == null) { next = (long) r[6]; continue; }    // went since the scan: its marker follows
                it.put("origin", r[4]);
                it.put("data", data);
                bytes += size(data);
            }
            if (bytes > PAGE_BYTES && !items.isEmpty()) { more = true; break; }
            items.add(it);
            next = (long) r[6];
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("node", node);
        out.put("faces", myFaces());
        out.put("items", items);
        out.put("next", next);
        out.put("more", more);
        return out;
    }

    /** For a dashboard: the peers, when each was last heard, and what went wrong if it wasn't. */
    public Map<String, Object> status() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String url : peers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", url);
            Peer p = byNode.values().stream().filter(x -> x.url().equals(url)).findFirst().orElse(null);
            m.put("lastHeard", p == null ? null : p.seen());
            m.put("online", p != null && System.currentTimeMillis() - p.seen() < PEER_FRESH.toMillis());
            m.put("error", lastError.get(url));
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("on", on());
        out.put("peers", list);
        return out;
    }

    // ---- taking a peer's changes -------------------------------------------------------------------

    /** Asks a peer for its changes since the last time and takes them, page by page. */
    void pull(String url) {
        long cursor;
        synchronized (db) {
            String c = one("SELECT cursor FROM sync_peers WHERE url = ?", url);
            cursor = c == null ? 0 : Long.parseLong(c);
        }
        for (int page = 0; page < 50; page++) {
            JsonNode r;
            try {
                HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url + "/sync/changes?since=" + cursor
                                + "&from=" + URLEncoder.encode(node, StandardCharsets.UTF_8)))
                        .header("X-Sync-Key", new String(key, StandardCharsets.UTF_8)).timeout(Duration.ofSeconds(60)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() != 200) { failed(url, "HTTP " + res.statusCode()); return; }
                r = json.readTree(res.body());
            } catch (Exception e) {
                failed(url, e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
                return;
            }
            String peerNode = r.path("node").asText("");
            if (peerNode.isEmpty() || peerNode.equals(node)) { failed(url, "that's this server"); return; }
            List<Map<String, String>> theirFaces = new ArrayList<>();
            for (JsonNode f : r.path("faces")) theirFaces.add(json.convertValue(f, json.getTypeFactory().constructMapType(Map.class, String.class, String.class)));
            byNode.put(peerNode, new Peer(url, System.currentTimeMillis(), theirFaces));
            if (lastError.remove(url) != null) log.info("Peer sync: {} answers again", url);
            long next = take(r.path("items"), cursor, r.path("next").asLong(cursor));
            synchronized (db) {
                exec("INSERT INTO sync_peers (url, node, cursor) VALUES (?, ?, ?) "
                        + "ON CONFLICT (url) DO UPDATE SET node = excluded.node, cursor = excluded.cursor", url, peerNode, next);
            }
            if (next == cursor || !r.path("more").asBoolean(false)) break;
            cursor = next;
        }
    }

    private void failed(String url, String why) {
        if (!why.equals(lastError.put(url, why))) log.info("Peer sync: can't reach {} ({})", url, why);
    }

    /**
     * Applies a page of changes; answers the cursor to keep. A picture or recording whose person or
     * voice hasn't arrived yet waits (the cursor stays before it, so it's asked for again).
     */
    synchronized long take(JsonNode items, long cursor, long next) {
        List<JsonNode> waiting = new ArrayList<>();
        int took = 0;
        for (JsonNode it : items) {
            if (!apply(it)) waiting.add(it);
            else took++;
        }
        for (int round = 0; round < 2 && !waiting.isEmpty(); round++) waiting.removeIf(this::apply);
        if (!waiting.isEmpty()) {
            long first = waiting.stream().mapToLong(i -> i.path("seq").asLong()).min().orElse(next);
            next = Math.max(cursor, first - 1);
        }
        if (took > 0) log.debug("Peer sync: took {} changes", took);
        return next;
    }

    /** One change from a peer; false when it must wait for its parent. */
    boolean apply(JsonNode it) {
        String kind = it.path("kind").asText(), uid = it.path("uid").asText();
        long updated = it.path("updated").asLong();
        if (!KINDS.contains(kind) || !kept(kind) || uid.isEmpty()) return true;
        try {
            Meta m;
            synchronized (db) { m = metaByUid(kind, uid); }
            if (it.path("gone").asBoolean(false)) {
                synchronized (db) {
                    exec("INSERT INTO sync_gone (kind, uid, at, seq) VALUES (?, ?, ?, ?) "
                            + "ON CONFLICT (kind, uid) DO UPDATE SET at = max(at, excluded.at)", kind, uid, updated, nextSeq());
                }
                if (m != null && m.updated() <= updated) {
                    remove(kind, m.key());
                    synchronized (db) { exec("DELETE FROM sync_meta WHERE kind = ? AND uid = ?", kind, uid); }
                }
                return true;
            }
            Long goneAt;
            synchronized (db) {
                String g = one("SELECT at FROM sync_gone WHERE kind = ? AND uid = ?", kind, uid);
                goneAt = g == null ? null : Long.parseLong(g);
            }
            if (goneAt != null && goneAt >= updated) return true;          // deleted here after that change
            Map<String, Object> data = asMap(it.path("data"));
            String origin = it.path("origin").asText("");
            String h = hash(data);
            if (m != null) {
                if (m.hash().equals(h)) return true;
                if (m.updated() > updated || (m.updated() == updated && m.origin().compareTo(origin) >= 0)) return true;   // ours is newer
            }
            String at = write(kind, m == null ? null : m.key(), data);
            if (at == null) return false;
            if (at.isEmpty()) return true;
            synchronized (db) {
                Meta there = metas("WHERE kind = ? AND key = ?", kind, at).stream().findFirst().orElse(null);
                if (there != null && !there.uid().equals(uid)) {          // a stale row's id, taken again
                    exec("DELETE FROM sync_meta WHERE kind = ? AND key = ?", kind, at);
                    gone(kind, there.uid(), System.currentTimeMillis());
                }
                if (m == null) {
                    exec("INSERT INTO sync_meta (kind, key, uid, origin, updated, seq, hash) VALUES (?, ?, ?, ?, ?, ?, ?)",
                            kind, at, uid, origin, updated, nextSeq(), h);
                } else {
                    exec("UPDATE sync_meta SET key = ?, origin = ?, updated = ?, seq = ?, hash = ? WHERE kind = ? AND uid = ?",
                            at, origin, updated, nextSeq(), h, kind, uid);
                }
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Peer sync: couldn't take a {} change: {}", kind, e.getMessage());
            return true;
        }
    }

    // ---- writing a row -----------------------------------------------------------------------------

    /** Writes a peer's row (over the one at key, or as a new one): its key here; null to wait for its parent; "" to skip. */
    private String write(String kind, String key, Map<String, Object> p) {
        AtomicReference<String> out = new AtomicReference<>();
        switch (kind) {
            case "person" -> faces.syncApply(() -> {
                synchronized (db) {
                    Object[] v = {p.get("name"), num(p.get("first")), num(p.get("last")), num(p.get("seen"))};
                    if (key != null && exec("UPDATE people SET name = ?, first = ?, last = ?, seen = ? WHERE id = ?", v[0], v[1], v[2], v[3], Integer.parseInt(key)) > 0) {
                        out.set(key);
                    } else {
                        exec("INSERT INTO people (name, first, last, seen) VALUES (?, ?, ?, ?)", v);
                        out.set(one("SELECT last_insert_rowid()"));
                    }
                }
            });
            case "shot" -> {
                String owner = parent("person", (String) p.get("person"));
                if (owner == null || owner.isEmpty()) return owner;
                faces.syncApply(() -> {
                    synchronized (db) {
                        if (key != null) deleteShot(key);
                        int person = Integer.parseInt(owner);
                        byte[] jpeg = unb64(p.get("jpeg"));
                        long at = num(p.get("at")), px = num(p.get("px"));
                        int file = jpeg == null ? 0 : Integer.parseInt(one("SELECT COALESCE(MAX(file), 0) + 1 FROM "
                                + "(SELECT file FROM shots WHERE person = ? UNION ALL SELECT file FROM face_images WHERE person = ?)", person, person));
                        exec("INSERT INTO shots (person, file, at, px, src, v) VALUES (?, ?, ?, ?, ?, ?)",
                                person, file, at, px, p.get("src"), unb64(p.get("v")));
                        if (jpeg != null) exec("INSERT OR REPLACE INTO face_images (person, file, jpeg) VALUES (?, ?, ?)", person, file, jpeg);
                        out.set(shotKey(person, file, at, px));
                    }
                });
            }
            case "voice" -> voices.syncApply(() -> {
                synchronized (db) {
                    Object[] v = {p.get("name"), num(p.get("first")), num(p.get("last")), num(p.get("heard")), p.get("withName"), num(p.get("withCount"))};
                    if (key != null && exec("UPDATE voices SET name = ?, first = ?, last = ?, heard = ?, with_name = ?, with_count = ? WHERE id = ?",
                            v[0], v[1], v[2], v[3], v[4], v[5], Integer.parseInt(key)) > 0) {
                        out.set(key);
                    } else {
                        exec("INSERT INTO voices (name, first, last, heard, with_name, with_count) VALUES (?, ?, ?, ?, ?, ?)", v);
                        out.set(one("SELECT last_insert_rowid()"));
                    }
                }
            });
            case "clip" -> {
                String owner = parent("voice", (String) p.get("voice"));
                if (owner == null || owner.isEmpty()) return owner;
                voices.syncApply(() -> {
                    synchronized (db) {
                        Object[] v = {Integer.parseInt(owner), num(p.get("at")), p.get("src"), ((Number) p.get("secs")).doubleValue(),
                                unb64(p.get("v")), unb64(p.get("wav"))};
                        if (key != null && exec("UPDATE voice_clips SET voice = ?, at = ?, src = ?, secs = ?, v = ?, wav = ? WHERE id = ?",
                                v[0], v[1], v[2], v[3], v[4], v[5], Integer.parseInt(key)) > 0) {
                            out.set(key);
                        } else {
                            exec("INSERT INTO voice_clips (voice, at, src, secs, v, wav) VALUES (?, ?, ?, ?, ?, ?)", v);
                            out.set(one("SELECT last_insert_rowid()"));
                        }
                    }
                });
            }
            case "memory" -> {
                synchronized (db) {
                    Object[] v = {p.get("text"), p.get("persona"), p.get("created"), p.get("about"), p.get("kind"), p.get("place")};
                    // What kind it is never goes back to a plain fact, so a peer that doesn't say leaves it.
                    if (key != null && exec("UPDATE memories SET text = ?, persona = ?, created = ?, about = ?, "
                            + "kind = COALESCE(?, kind), place = COALESCE(?, place) WHERE id = ?",
                            v[0], v[1], v[2], v[3], v[4], v[5], Integer.parseInt(key)) > 0) {
                        out.set(key);
                    } else {
                        exec("INSERT INTO memories (text, persona, created, about, kind, place) VALUES (?, ?, ?, ?, ?, ?)", v);
                        out.set(one("SELECT last_insert_rowid()"));
                    }
                }
            }
            case "notface" -> faces.syncApply(() -> {
                synchronized (db) {
                    if (key != null) exec("DELETE FROM not_faces WHERE id = ?", Integer.parseInt(key));
                    exec("INSERT INTO not_faces (at, src, v, jpeg) VALUES (?, ?, ?, ?)", num(p.get("at")), p.get("src"), unb64(p.get("v")), unb64(p.get("jpeg")));
                    out.set(one("SELECT last_insert_rowid()"));
                }
            });
            case "roomcam" -> {
                exec("INSERT INTO room_cams (camera, room, at, summary, epoch) VALUES (?, ?, ?, ?, ?) ON CONFLICT (camera) DO UPDATE SET "
                        + "camera = excluded.camera, room = excluded.room, at = excluded.at, summary = excluded.summary, epoch = excluded.epoch, note = NULL",
                        p.get("camera"), p.get("room"), num(p.get("at")), p.get("summary"), num(p.get("epoch")));
                out.set((String) p.get("camera"));
            }
            case "roomthing" -> {
                synchronized (db) {
                    Object[] v = {p.get("camera"), p.get("names"), p.get("place"), p.get("look"), p.get("box"),
                            num(p.get("first")), num(p.get("last")), num(p.get("seen")), num(p.get("epoch"))};
                    if (key != null && exec("UPDATE room_things SET camera = ?, names = ?, place = ?, look = ?, box = ?, first = ?, last = ?, seen = ?, epoch = ? WHERE id = ?",
                            v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], Long.parseLong(key)) > 0) {
                        out.set(key);
                    } else {
                        exec("INSERT INTO room_things (camera, names, place, look, box, first, last, seen, epoch) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", v);
                        out.set(one("SELECT last_insert_rowid()"));
                    }
                }
            }
            case "reminder" -> reminders.syncDoc(text -> {
                ArrayNode all = array(text);
                int id = -1;
                if (key != null) for (int i = 0; i < all.size(); i++)
                    if (all.get(i).path("id").asText().equals(key)) { id = all.get(i).path("id").asInt(); all.remove(i); break; }
                if (id < 0) { id = 0; for (JsonNode el : all) id = Math.max(id, el.path("id").asInt()); id++; }
                ObjectNode el = json.valueToTree(p);
                el.put("id", id);
                all.add(el);
                out.set(String.valueOf(id));
                return all.toString();
            });
            case "message" -> facets.syncDoc(text -> {
                ArrayNode all = array(text);
                String k = messageKey(json.valueToTree(p));
                for (int i = all.size() - 1; i >= 0; i--) {
                    String ki = messageKey(all.get(i));
                    if (ki.equals(k) || ki.equals(key)) all.remove(i);
                }
                all.add(json.valueToTree(p));
                out.set(k);
                return all.toString();
            });
            default -> { return ""; }
        }
        return out.get();
    }

    /** A row that went on a peer goes here too. */
    private void remove(String kind, String key) {
        switch (kind) {
            case "person" -> faces.syncApply(() -> {
                synchronized (db) {
                    int id = Integer.parseInt(key);
                    exec("DELETE FROM shots WHERE person = ?", id);
                    exec("DELETE FROM face_images WHERE person = ?", id);
                    exec("DELETE FROM people WHERE id = ?", id);
                }
            });
            case "shot" -> faces.syncApply(() -> { synchronized (db) { deleteShot(key); } });
            case "voice" -> voices.syncApply(() -> {
                synchronized (db) {
                    exec("DELETE FROM voice_clips WHERE voice = ?", Integer.parseInt(key));
                    exec("DELETE FROM voices WHERE id = ?", Integer.parseInt(key));
                }
            });
            case "clip" -> voices.syncApply(() -> { synchronized (db) { exec("DELETE FROM voice_clips WHERE id = ?", Integer.parseInt(key)); } });
            case "memory" -> {
                synchronized (db) {
                    exec("DELETE FROM memories WHERE id = ?", Integer.parseInt(key));
                    exec("DELETE FROM memory_vectors WHERE id = ?", Integer.parseInt(key));
                }
            }
            case "notface" -> faces.syncApply(() -> exec("DELETE FROM not_faces WHERE id = ?", Integer.parseInt(key)));
            case "roomcam" -> exec("DELETE FROM room_cams WHERE camera = ?", key);
            case "roomthing" -> exec("DELETE FROM room_things WHERE id = ?", Long.parseLong(key));
            case "reminder" -> reminders.syncDoc(text -> {
                ArrayNode all = array(text);
                for (int i = all.size() - 1; i >= 0; i--) if (all.get(i).path("id").asText().equals(key)) all.remove(i);
                return all.toString();
            });
            case "message" -> facets.syncDoc(text -> {
                ArrayNode all = array(text);
                for (int i = all.size() - 1; i >= 0; i--) if (messageKey(all.get(i)).equals(key)) all.remove(i);
                return all.toString();
            });
            default -> { }
        }
    }

    /** A parent's key here: null while it hasn't arrived, "" when it was deleted (skip the child). */
    private String parent(String kind, String uid) {
        if (uid == null) return "";
        synchronized (db) {
            Meta m = metaByUid(kind, uid);
            if (m != null) return m.key();
            return one("SELECT 1 FROM sync_gone WHERE kind = ? AND uid = ?", kind, uid) != null ? "" : null;
        }
    }

    private void deleteShot(String key) {
        String[] k = key.split(":");
        int person = Integer.parseInt(k[0]), file = Integer.parseInt(k[1]);
        if (file > 0) {
            exec("DELETE FROM shots WHERE person = ? AND file = ?", person, file);
            exec("DELETE FROM face_images WHERE person = ? AND file = ?", person, file);
        } else if (k.length >= 4) {
            exec("DELETE FROM shots WHERE person = ? AND file = 0 AND at = ? AND px = ?", person, Long.parseLong(k[2]), Long.parseLong(k[3]));
        }
    }

    /** A picture's key: person and picture number; one without a picture by when and how big. */
    static String shotKey(int person, int file, long at, long px) {
        return file > 0 ? person + ":" + file : person + ":0:" + at + ":" + px;
    }

    // ---- small helpers (callers hold db where they touch it) -----------------------------------------

    private String messageKey(JsonNode el) {
        return messageKey(el.path("to").asText(null), el.path("from").asText(null), el.path("message").asText(null), el.path("at").asLong());
    }

    private Map<String, String> uids(String kind) {
        Map<String, String> out = new HashMap<>();
        for (Meta m : metas("WHERE kind = ?", kind)) out.put(m.key(), m.uid());
        return out;
    }

    private Meta metaByUid(String kind, String uid) {
        return metas("WHERE kind = ? AND uid = ?", kind, uid).stream().findFirst().orElse(null);
    }

    private List<Meta> metas(String where, Object... args) {
        List<Meta> out = new ArrayList<>();
        each("SELECT kind, key, uid, origin, updated, seq, hash FROM sync_meta " + where,
                r -> out.add(new Meta(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7))), args);
        return out;
    }

    private void gone(String kind, String uid, long at) {
        exec("INSERT INTO sync_gone (kind, uid, at, seq) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (kind, uid) DO UPDATE SET at = excluded.at, seq = excluded.seq", kind, uid, at, nextSeq());
    }

    private long nextSeq() {
        String s = state("seq");
        long n = (s == null ? 0 : Long.parseLong(s)) + 1;
        state("seq", String.valueOf(n));
        return n;
    }

    private String state(String k) { return one("SELECT v FROM sync_state WHERE k = ?", k); }

    private void state(String k, String v) {
        exec("INSERT INTO sync_state (k, v) VALUES (?, ?) ON CONFLICT (k) DO UPDATE SET v = excluded.v", k, v);
    }

    private interface Row { void take(ResultSet r) throws SQLException; }

    private void each(String sql, Row row, Object... args) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                try (ResultSet r = p.executeQuery()) { while (r.next()) row.take(r); }
            } catch (SQLException e) {
                throw new IllegalStateException("Sync: " + e.getMessage(), e);
            }
        }
    }

    private String one(String sql, Object... args) {
        String[] out = {null};
        each(sql, r -> { if (out[0] == null) out[0] = r.getString(1); }, args);
        return out[0];
    }

    private int exec(String sql, Object... args) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                return p.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("Sync: " + e.getMessage(), e);
            }
        }
    }

    private ArrayNode array(String text) {
        try {
            JsonNode n = text == null || text.isBlank() ? null : json.readTree(text);
            return n instanceof ArrayNode a ? a : json.createArrayNode();
        } catch (Exception e) {
            return json.createArrayNode();
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(JsonNode n) {
        return new TreeMap<>(json.convertValue(n, Map.class));
    }

    String hash(Map<String, Object> payload) {
        try {
            return sha(canon.writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private long size(Map<String, Object> data) {
        long n = 64;
        for (Object v : data.values()) n += v == null ? 4 : v.toString().length() + 16;
        return n;
    }

    private static String sha(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String b64(byte[] b) { return b == null ? null : Base64.getEncoder().encodeToString(b); }

    private static byte[] unb64(Object s) { return s == null ? null : Base64.getDecoder().decode((String) s); }

    private static long num(Object o) { return o == null ? 0 : ((Number) o).longValue(); }

    private static String nz(String s) { return s == null ? "" : s; }
}
