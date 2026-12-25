package facet.mcp.tools;

import facet.mcp.hub.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Who is speaking, by voice alone: the voices the Facets have heard, kept next to the faces.
 *
 * Every turn's speech (the app's and the boards' recordings, POST /voices/identify) goes to the
 * voiceprint helper (voiceprint/voiceprint_server.py, on 127.0.0.1), which turns it
 * into a 192-number ECAPA fingerprint. This matches it against the voices so far: one that
 * matches is that voice; a clear new one (enough speech, unlike every voice) starts an unnamed
 * entry. Each fingerprint a voice is known by is a "clip", kept with its sound so the People page
 * can play it, and a wrong one can be removed.
 *
 * A voice is linked to a person by name, as memories are. An unnamed voice gets its name on the
 * People page, or by itself: heard LINK_AFTER times while a camera in the room saw exactly one
 * known person, the same one each time, it's theirs.
 */
@Service
public class VoiceIndex {

    private static final Logger log = LoggerFactory.getLogger(VoiceIndex.class);
    static final double SAME = 0.45;             // ECAPA cosine: the same speaker at or above
    static final double UNSURE = 0.30;           // between the two: not sure, so neither a match nor a new voice
    static final double NEW_CLIP_BELOW = 0.70;   // a match this unlike the clips so far is worth keeping
    static final double NEW_MIN_SPEECH = 1.5;    // seconds of speech for a new voice or a new clip
    static final int MAX_CLIPS = 10, MAX_VOICES = 200, LINK_AFTER = 3;
    static final int KEEP_SECONDS = 10;          // the sound kept with a clip, at most
    static final Duration UNNAMED_KEEP = Duration.ofDays(30), HEALTH_EVERY = Duration.ofSeconds(30);

    /** One fingerprint a voice is known by. Its sound is in the database (voice_clips.wav). */
    public static class Clip {
        public int id;
        public float[] v;
        public long at;
        public String from = "";
        public double secs;
    }

    /** One voice: named or not yet. */
    public static class Voice {
        public int id;
        public String name;
        public long first, last;
        public int heard;
        public String withName;                   // the one known person a camera saw while it spoke
        public int withCount;
        public List<Clip> clips = new ArrayList<>();
    }

    /** A fingerprint and how much speech it came from (no fingerprint: too little speech). */
    public record Print(float[] v, double speech) {}

    /** Who spoke: the voice entry (null: none), its name (null: unnamed or unknown), how alike. */
    public record Heard(Integer id, String name, double like, double speech, boolean known) {}

    public record Added(String said, String name, boolean added, boolean ask) {}

    private final Db db;
    private final Function<byte[], Print> printer;
    private final List<Voice> voices = new ArrayList<>();
    private final Runnable healthCheck;
    private volatile boolean helperUp;
    private volatile long checkedAt;

    @Autowired
    public VoiceIndex(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                      @Value("${mcp.voiceprint.url:http://127.0.0.1:8291}") String helper) {
        this(dataDir, new Helper(helper));
    }

    private VoiceIndex(String dataDir, Helper h) {
        this(dataDir, h::print, h::up);
    }

    /** Tests: fingerprints from a function, the helper always there. */
    VoiceIndex(String dataDir, Function<byte[], Print> printer) {
        this(dataDir, printer, () -> true);
    }

    private VoiceIndex(String dataDir, Function<byte[], Print> printer, java.util.function.BooleanSupplier up) {
        this.db = Db.at(dataDir);
        this.printer = printer;
        this.healthCheck = () -> helperUp = up.getAsBoolean();
        synchronized (db) {
            try (var st = db.conn().createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS voices (id INTEGER PRIMARY KEY, name TEXT, first INTEGER, last INTEGER, "
                        + "heard INTEGER, with_name TEXT, with_count INTEGER)");
                st.execute("CREATE TABLE IF NOT EXISTS voice_clips (id INTEGER PRIMARY KEY, voice INTEGER NOT NULL, at INTEGER, "
                        + "src TEXT, secs REAL, v BLOB NOT NULL, wav BLOB)");
                st.execute("CREATE INDEX IF NOT EXISTS voice_clips_voice ON voice_clips (voice)");
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("Can't make the voice tables: " + e.getMessage(), e);
            }
        }
        load();
    }

    private void load() {
        synchronized (db) {
            try (var st = db.conn().createStatement()) {
                Map<Integer, Voice> byId = new LinkedHashMap<>();
                try (var r = st.executeQuery("SELECT id, name, first, last, heard, with_name, with_count FROM voices ORDER BY id")) {
                    while (r.next()) {
                        Voice v = new Voice();
                        v.id = r.getInt(1); v.name = r.getString(2); v.first = r.getLong(3); v.last = r.getLong(4);
                        v.heard = r.getInt(5); v.withName = r.getString(6); v.withCount = r.getInt(7);
                        byId.put(v.id, v);
                    }
                }
                try (var r = st.executeQuery("SELECT id, voice, at, src, secs, v FROM voice_clips ORDER BY id")) {
                    while (r.next()) {
                        Voice v = byId.get(r.getInt(2));
                        if (v == null) continue;
                        Clip c = new Clip();
                        c.id = r.getInt(1); c.at = r.getLong(3); c.from = r.getString(4); c.secs = r.getDouble(5);
                        c.v = Db.floats(r.getBytes(6));
                        v.clips.add(c);
                    }
                }
                voices.addAll(byId.values());
            } catch (java.sql.SQLException e) {
                log.warn("Couldn't read the voices: {}", e.getMessage());
            }
        }
    }

    /** Peer sync (hub.Sync): changes the tables under this index's lock, then reads them again. */
    public synchronized void syncApply(Runnable change) {
        change.run();
        voices.clear();
        load();
    }

    /** Whether the voiceprint helper answers (checked every HEALTH_EVERY at most). */
    public boolean ready() {
        long now = System.currentTimeMillis();
        if (now - checkedAt > HEALTH_EVERY.toMillis()) { checkedAt = now; healthCheck.run(); }
        return helperUp;
    }

    // ---- hearing someone ----------------------------------------------------------------------------

    /**
     * One turn's speech: who said it. from: the Facet that heard it; present: the known people a
     * camera in its room sees now (for linking an unnamed voice to its person).
     */
    public Heard identify(byte[] wav, String from, List<String> present) {
        Print p = printer.apply(wav);
        if (p == null || p.v() == null) return new Heard(null, null, 0, p == null ? 0 : p.speech(), false);
        synchronized (this) {
            long now = System.currentTimeMillis();
            Match m = best(p.v());
            Voice v;
            if (m != null && m.like >= SAME) {
                v = m.voice;
                if (m.like < NEW_CLIP_BELOW && p.speech() >= NEW_MIN_SPEECH && v.clips.size() < MAX_CLIPS)
                    addClip(v, p, wav, from, now);
            } else if ((m == null || m.like < UNSURE) && p.speech() >= NEW_MIN_SPEECH) {
                prune();
                if (voices.size() >= MAX_VOICES) return new Heard(null, null, m == null ? 0 : m.like, p.speech(), false);
                v = newVoice(null, now);
                addClip(v, p, wav, from, now);
            } else {
                return new Heard(null, null, m == null ? 0 : round(m.like), p.speech(), false);
            }
            v.heard++;
            v.last = now;
            if (v.name == null) link(v, present);
            saveVoice(v);
            return new Heard(v.id, v.name, m == null ? 1 : round(m.like), p.speech(), v.name != null);
        }
    }

    /** An unnamed voice heard while a camera saw exactly one known person: theirs, after LINK_AFTER times. */
    private void link(Voice v, List<String> present) {
        List<String> known = present == null ? List.of() : present.stream().filter(Objects::nonNull).map(String::trim)
                .filter(s -> !s.isEmpty()).distinct().toList();
        if (known.size() != 1) return;
        String n = known.get(0);
        if (n.equalsIgnoreCase(v.withName)) v.withCount++;
        else { v.withName = n; v.withCount = 1; }
        if (v.withCount >= LINK_AFTER) {
            log.info("Voice {} is {}'s: heard {} times while only they were in view", v.id, n, v.withCount);
            nameVoice(v, n);
        }
    }

    // ---- a voice added by hand (the People page: Record voice) ---------------------------------------

    /** Same idea as a face added by hand: match first; nobody matched and no name: ask who it is. */
    public synchronized Added enroll(byte[] wav, String name, String from) {
        Print p = printer.apply(wav);
        String n = clean(name);
        if (p == null) return new Added("Voice recognition isn't running on the tool server.", null, false, false);
        if (p.v() == null || p.speech() < NEW_MIN_SPEECH)
            return new Added("Not enough speech in that: say a sentence or two.", null, false, false);
        long now = System.currentTimeMillis();
        Match m = best(p.v());
        if (m != null && m.like >= SAME) {
            Voice v = m.voice;
            if (v.name != null && !n.isEmpty() && !v.name.equalsIgnoreCase(n))
                return new Added("That sounds like " + v.name + ", not " + n + ", so it wasn't added.", v.name, false, false);
            if (v.name == null && n.isEmpty())
                return new Added("That voice was heard before, but nobody's named it: who is it?", null, false, true);
            boolean kept = m.like < NEW_CLIP_BELOW && v.clips.size() < MAX_CLIPS;
            if (kept) addClip(v, p, wav, from, now);
            v.last = now;
            if (v.name == null) {
                nameVoice(v, n);
                return new Added("Recognized that voice from before: it's " + v.name + " now.", v.name, true, false);
            }
            saveVoice(v);
            return kept ? new Added("That's " + v.name + ": kept as a new sample of their voice.", v.name, true, false)
                        : new Added("That's " + v.name + "'s voice: already known, and this adds nothing new.", v.name, false, false);
        }
        if (n.isEmpty()) return new Added("No voice like that yet: who is it?", null, false, true);
        Voice v = byName(n).orElse(null);
        boolean fresh = v == null;
        if (fresh) v = newVoice(n, now);
        if (v.clips.size() >= MAX_CLIPS) return new Added(v.name + " has as many voice samples as they can: remove one first.", v.name, false, false);
        addClip(v, p, wav, from, now);
        v.last = now;
        saveVoice(v);
        return new Added(fresh ? "Added " + n + "'s voice." : "Added to " + v.name + "'s voice.", v.name, true, false);
    }

    // ---- the People page -----------------------------------------------------------------------------

    /** Every voice, newest first, with its clips (without fingerprints or sound). */
    public synchronized List<Map<String, Object>> catalog() {
        prune();
        return voices.stream().sorted(Comparator.comparingLong((Voice v) -> v.last).reversed()).map(v -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", v.id);
            m.put("name", v.name);
            m.put("heard", v.heard);
            m.put("first", v.first);
            m.put("last", v.last);
            m.put("clips", v.clips.stream().map(c -> {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("id", c.id);
                o.put("at", c.at);
                o.put("from", c.from);
                o.put("secs", c.secs);
                return o;
            }).toList());
            return m;
        }).toList();
    }

    public Optional<byte[]> clipSound(int clip) {
        synchronized (db) {
            try (var p = db.conn().prepareStatement("SELECT wav FROM voice_clips WHERE id = ?")) {
                p.setInt(1, clip);
                try (var r = p.executeQuery()) { return r.next() ? Optional.ofNullable(r.getBytes(1)) : Optional.empty(); }
            } catch (java.sql.SQLException e) {
                return Optional.empty();
            }
        }
    }

    /** Names (or renames) a voice; a name another voice has merges the two. "" unnames it. */
    public synchronized String name(int id, String name) {
        Voice v = byId(id).orElse(null);
        if (v == null) return "No such voice.";
        String n = clean(name);
        if (n.isEmpty()) { v.name = null; v.withName = null; v.withCount = 0; saveVoice(v); return "Named: (nobody yet)."; }
        return nameVoice(v, n);
    }

    private String nameVoice(Voice v, String n) {
        Voice other = voices.stream().filter(x -> x != v && x.name != null && x.name.equalsIgnoreCase(n)).findFirst().orElse(null);
        if (other != null) { merge(v, other); return "Named " + other.name + " (the same voice as before: merged)."; }
        v.name = n;
        saveVoice(v);
        return "Named " + n + ".";
    }

    /** Someone was renamed (or merged) on the People page: their voice follows the name. */
    public synchronized void renamed(String was, String to) {
        String n = clean(to);
        if (n.isEmpty()) return;
        byName(was).ifPresent(v -> nameVoice(v, n));
    }

    public synchronized boolean remove(int id) {
        Voice v = byId(id).orElse(null);
        if (v == null) return false;
        voices.remove(v);
        sql("DELETE FROM voice_clips WHERE voice = ?", id);
        sql("DELETE FROM voices WHERE id = ?", id);
        return true;
    }

    /** Drops one clip; the last one drops the voice. */
    public synchronized String removeClip(int clip) {
        for (Voice v : voices) {
            Clip c = v.clips.stream().filter(x -> x.id == clip).findFirst().orElse(null);
            if (c == null) continue;
            v.clips.remove(c);
            sql("DELETE FROM voice_clips WHERE id = ?", clip);
            if (v.clips.isEmpty()) { remove(v.id); return "Removed (that was the last sample, so the voice is gone)."; }
            return "Removed.";
        }
        return "No such sample.";
    }

    /** The names with a voice. */
    public synchronized List<String> names() {
        return voices.stream().map(v -> v.name).filter(Objects::nonNull).toList();
    }

    // ---- inside --------------------------------------------------------------------------------------

    private record Match(Voice voice, double like) {}

    private Match best(float[] v) {
        Match top = null;
        for (Voice x : voices) {
            for (Clip c : x.clips) {
                double d = dot(v, c.v);
                if (top == null || d > top.like) top = new Match(x, d);
            }
        }
        return top;
    }

    private Voice newVoice(String name, long now) {
        Voice v = new Voice();
        v.name = name;
        v.first = now;
        v.last = now;
        synchronized (db) {
            try (var p = db.conn().prepareStatement("INSERT INTO voices (name, first, last, heard, with_count) VALUES (?, ?, ?, 0, 0)",
                    java.sql.Statement.RETURN_GENERATED_KEYS)) {
                p.setString(1, name);
                p.setLong(2, now);
                p.setLong(3, now);
                p.executeUpdate();
                try (var k = p.getGeneratedKeys()) { k.next(); v.id = k.getInt(1); }
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("Couldn't add a voice: " + e.getMessage(), e);
            }
        }
        voices.add(v);
        return v;
    }

    private void addClip(Voice v, Print p, byte[] wav, String from, long now) {
        Clip c = new Clip();
        c.v = p.v();
        c.at = now;
        c.from = from == null ? "" : from;
        c.secs = round(p.speech());
        synchronized (db) {
            try (var s = db.conn().prepareStatement("INSERT INTO voice_clips (voice, at, src, secs, v, wav) VALUES (?, ?, ?, ?, ?, ?)",
                    java.sql.Statement.RETURN_GENERATED_KEYS)) {
                s.setInt(1, v.id);
                s.setLong(2, now);
                s.setString(3, c.from);
                s.setDouble(4, c.secs);
                s.setBytes(5, Db.blob(c.v));
                s.setBytes(6, shorten(wav, KEEP_SECONDS));
                s.executeUpdate();
                try (var k = s.getGeneratedKeys()) { k.next(); c.id = k.getInt(1); }
            } catch (java.sql.SQLException e) {
                log.warn("Couldn't keep a voice sample: {}", e.getMessage());
                return;
            }
        }
        v.clips.add(c);
    }

    private void saveVoice(Voice v) {
        sql("UPDATE voices SET name = ?, first = ?, last = ?, heard = ?, with_name = ?, with_count = ? WHERE id = ?",
                v.name, v.first, v.last, v.heard, v.withName, v.withCount, v.id);
    }

    private void merge(Voice from, Voice into) {
        for (Clip c : new ArrayList<>(from.clips)) {
            if (into.clips.size() >= MAX_CLIPS) { sql("DELETE FROM voice_clips WHERE id = ?", c.id); continue; }
            sql("UPDATE voice_clips SET voice = ? WHERE id = ?", into.id, c.id);
            into.clips.add(c);
        }
        into.heard += from.heard;
        into.first = Math.min(into.first, from.first);
        into.last = Math.max(into.last, from.last);
        voices.remove(from);
        sql("DELETE FROM voices WHERE id = ?", from.id);
        saveVoice(into);
    }

    private void prune() {
        long now = System.currentTimeMillis();
        for (Voice v : voices.stream().filter(v -> v.name == null && now - v.last > UNNAMED_KEEP.toMillis()).toList()) remove(v.id);
    }

    private Optional<Voice> byId(int id) { return voices.stream().filter(v -> v.id == id).findFirst(); }

    private Optional<Voice> byName(String name) {
        String n = clean(name);
        return n.isEmpty() ? Optional.empty() : voices.stream().filter(v -> v.name != null && v.name.equalsIgnoreCase(n)).findFirst();
    }

    private int sql(String q, Object... args) {
        synchronized (db) {
            try (var p = db.conn().prepareStatement(q)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                return p.executeUpdate();
            } catch (java.sql.SQLException e) {
                log.warn("Voices: {}", e.getMessage());
                return 0;
            }
        }
    }

    private static String clean(String name) {
        String n = name == null ? "" : name.replaceAll("[\"\\n\\r]", "").trim();
        return n.length() > 40 ? n.substring(0, 40) : n;
    }

    private static double round(double d) { return Math.round(d * 1000) / 1000.0; }

    static double dot(float[] a, float[] b) {
        double d = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) d += a[i] * b[i];
        return d;
    }

    /** A 16-bit PCM WAV cut to at most this many seconds (anything else is kept as it came, up to 1 MB). */
    static byte[] shorten(byte[] wav, int seconds) {
        try {
            ByteBuffer b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
            if (wav.length < 44 || b.getInt(0) != 0x46464952 || b.getInt(8) != 0x45564157) return wav.length <= 1 << 20 ? wav : null;
            int pos = 12, rate = 0, align = 0;
            while (pos + 8 <= wav.length) {
                int id = b.getInt(pos), size = b.getInt(pos + 4);
                if (id == 0x20746d66) { rate = b.getInt(pos + 12); align = b.getShort(pos + 20); }
                if (id == 0x61746164) {
                    int start = pos + 8, have = Math.min(size, wav.length - start);
                    int keep = rate > 0 && align > 0 ? Math.min(have, rate * align * seconds) : have;
                    if (keep == have && start + have == wav.length) return wav;
                    byte[] out = new byte[start + keep];
                    System.arraycopy(wav, 0, out, 0, start + keep);
                    ByteBuffer o = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
                    o.putInt(4, out.length - 8);
                    o.putInt(pos + 4, keep);
                    return out;
                }
                pos += 8 + size + (size & 1);
            }
        } catch (RuntimeException ignored) { }
        return wav.length <= 1 << 20 ? wav : null;
    }

    /** The voiceprint helper, over HTTP. */
    static final class Helper {
        private final String base;
        private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2)).build();
        private final ObjectMapper json = new ObjectMapper();

        Helper(String base) { this.base = base.replaceAll("/+$", ""); }

        Print print(byte[] audio) {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(base + "/embed"))
                        .timeout(Duration.ofSeconds(10)).header("Content-Type", "audio/wav")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(audio)).build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() != 200) return new Print(null, 0);
                JsonNode j = json.readTree(r.body());
                double speech = j.path("speech").asDouble();
                JsonNode v = j.get("v");
                if (v == null || !v.isArray()) return new Print(null, speech);
                float[] f = new float[v.size()];
                for (int i = 0; i < f.length; i++) f[i] = (float) v.get(i).asDouble();
                return new Print(f, speech);
            } catch (Exception e) {
                log.debug("voiceprint: {}", e.toString());
                return null;
            }
        }

        boolean up() {
            try {
                return http.send(HttpRequest.newBuilder(URI.create(base + "/health")).timeout(Duration.ofSeconds(2)).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
            } catch (Exception e) {
                return false;
            }
        }
    }
}
