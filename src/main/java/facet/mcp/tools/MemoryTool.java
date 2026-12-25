package facet.mcp.tools;

import facet.mcp.hub.Db;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

/**
 * Long-term memory shared by all bots: short facts about the user and their world,
 * kept in the database (Db: the memories and memory_vectors tables; once memory.json). A fact can be tagged with a persona to keep it to that persona.
 * With an embedding model (mcp.memory.embed-url), recall with a query finds facts by meaning,
 * and a fact that says the same as one already kept isn't saved twice. The vectors are kept
 * apart, in memory-vectors.json, so memory.json stays readable; they're rebuilt as needed.
 *
 * A fact can be about a person (about: their name, as in the People catalog), given by the persona
 * or found in the fact when it names someone the catalog knows. Recall can ask for the facts
 * about the people in the room too, so every persona gets to know each of them; the People page
 * lists, adds and removes a person's facts (GET/POST /memories, DELETE /memories/{id}).
 */
@Service
public class MemoryTool {

    public record Memory(int id, String text, String persona, String created, String about) {
        public Memory(int id, String text, String persona, String created) { this(id, text, persona, created, null); }
    }

    /** A fact's vector, and the text it was made from (an edited fact gets a new one). */
    public record Vec(int id, String text, float[] v) {}

    /** Two facts this alike say the same thing ("sister is named Dana" vs "has a sister called Dana" ~0.98;
     *  "sister Dana" vs "brother Dan" ~0.78 with qwen3-embed). */
    static final double SAME = 0.9;

    /** Qwen3 embedding models want an instruction on the query side only. */
    static final String QUERY = "Instruct: Given something a user said to their assistant, retrieve remembered "
            + "facts about the user that are relevant to it\nQuery: ";

    private final Path file;
    private final Path vecFile;
    private final Embedder embedder;      // null: words only
    private final FaceIndex faces;        // the names it knows, to tell who a fact is about (null: none)

    public MemoryTool(String dataDir) { this(dataDir, null, null); }

    public MemoryTool(String dataDir, Embedder embedder) { this(dataDir, embedder, null); }

    @Autowired
    public MemoryTool(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                      Embedder embedder, FaceIndex faces) {
        this.file = Path.of(dataDir, "memory.json");
        this.vecFile = Path.of(dataDir, "memory-vectors.json");
        this.embedder = embedder;
        this.faces = faces;
        this.db = Db.at(dataDir);
        moveIn();
    }

    // ---- the tables -------------------------------------------------------------------------------

    private final Db db;

    /** memory.json and memory-vectors.json, once: into the tables. */
    private void moveIn() {
        ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        try {
            if (!db.movedIn("memory.json")) {
                if (Files.exists(file))
                    for (Memory m : json.<List<Memory>>readValue(file.toFile(), json.getTypeFactory().constructCollectionType(List.class, Memory.class)))
                        insert(m);
                db.markMovedIn("memory.json", file);
            }
            if (!db.movedIn("memory-vectors.json")) {
                if (Files.exists(vecFile))
                    for (Vec v : json.<List<Vec>>readValue(vecFile.toFile(), json.getTypeFactory().constructCollectionType(List.class, Vec.class)))
                        putVec(v);
                db.markMovedIn("memory-vectors.json", vecFile);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Couldn't move the memories into the database: " + e.getMessage(), e);
        }
    }

    private static Memory memory(ResultSet r) throws SQLException {
        return new Memory(r.getInt(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5));
    }

    private List<Memory> query(String where, Object... args) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement("SELECT id, text, persona, created, about FROM memories " + where)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                List<Memory> out = new ArrayList<>();
                try (ResultSet r = p.executeQuery()) { while (r.next()) out.add(memory(r)); }
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("Couldn't read the memories: " + e.getMessage(), e);
            }
        }
    }

    private int update(String sql, Object... args) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                return p.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("Couldn't save the memories: " + e.getMessage(), e);
            }
        }
    }

    private List<Memory> all() { return query("ORDER BY id"); }

    private void insert(Memory m) {
        update("INSERT OR REPLACE INTO memories (id, text, persona, created, about) VALUES (?, ?, ?, ?, ?)",
                m.id(), m.text(), m.persona(), m.created(), m.about());
    }

    private void delete(int id) {
        update("DELETE FROM memories WHERE id = ?", id);
        update("DELETE FROM memory_vectors WHERE id = ?", id);
    }

    private void putVec(Vec v) {
        update("INSERT OR REPLACE INTO memory_vectors (id, text, v) VALUES (?, ?, ?)", v.id(), v.text(), Db.blob(v.v()));
    }

    private List<Vec> vecs() {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement("SELECT id, text, v FROM memory_vectors");
                 ResultSet r = p.executeQuery()) {
                List<Vec> out = new ArrayList<>();
                while (r.next()) out.add(new Vec(r.getInt(1), r.getString(2), Db.floats(r.getBytes(3))));
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("Couldn't read the memory vectors: " + e.getMessage(), e);
            }
        }
    }

    public String remember(String fact, String persona) { return remember(fact, persona, null); }

    public String recall(String query, String persona, Integer limit) { return recall(query, persona, limit, null); }

    /** Who a fact is about: the name given, else a name from the People catalog it mentions. */
    String aboutOf(String fact, String about) {
        if (about != null && !about.isBlank()) {
            String a = about.strip();
            if (a.length() > 40 || a.equalsIgnoreCase("user") || a.equalsIgnoreCase("the user")) return null;
            return a;
        }
        if (faces == null) return null;
        for (String n : faces.names())
            if (java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(n) + "\\b", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(fact).find())
                return n;
        return null;
    }

    @Tool(name = "memory_remember", description = "Save a fact to long-term memory so it is remembered in future "
            + "conversations: the user's name, people in their life, preferences, plans, or anything they ask you to "
            + "remember. Store one short, self-contained fact per call, in the third person "
            + "(e.g. 'The user's sister is named Dana', or 'Robin loves horses').")
    public synchronized String remember(
            @ToolParam(description = "The fact, one short sentence") String fact,
            @ToolParam(description = "A persona name to keep the fact to that persona; omit to share it with all bots",
                    required = false) String persona,
            @ToolParam(description = "Who the fact is about, by name: the person you're talking to when you know who "
                    + "they are (see who is in the room with you), or the person it names", required = false) String about) {
        if (fact == null || fact.isBlank()) return "Error: fact is required";
        String f = fact.strip();
        List<Memory> all = all();
        for (Memory m : all) {
            if (m.text().equalsIgnoreCase(f)) return "Already remembered (#" + m.id() + "): " + m.text();
        }
        Map<Integer, float[]> vecs = vectors(all);
        float[] v = embedOne(f);
        if (vecs != null && v != null) {
            for (Memory m : all) {
                float[] mv = vecs.get(m.id());
                if (mv != null && Embedder.cosine(v, mv) >= SAME) return "Already remembered (#" + m.id() + "): " + m.text();
            }
        }
        int id = all.stream().mapToInt(Memory::id).max().orElse(0) + 1;
        String p = persona == null || persona.isBlank() ? null : persona.strip().toLowerCase(Locale.ROOT);
        insert(new Memory(id, f, p, LocalDate.now().toString(), aboutOf(f, about)));
        if (v != null) putVec(new Vec(id, f, v));
        return "Remembered (#" + id + "): " + f;
    }

    @Tool(name = "memory_recall", description = "Look up facts saved in long-term memory. Use it before answering "
            + "questions about the user's life, people, preferences or anything they told you before. "
            + "With no query it returns the most recent facts.")
    public synchronized String recall(
            @ToolParam(description = "Words to look for, e.g. 'sister' or 'allergies'; omit for the latest facts",
                    required = false) String query,
            @ToolParam(description = "Persona name: include that persona's own facts as well as shared ones",
                    required = false) String persona,
            @ToolParam(description = "Most facts to return, 1-50 (default 10)", required = false) Integer limit,
            @ToolParam(description = "People's names (comma-separated): their facts come first, e.g. who is in the room",
                    required = false) String about) {
        int n = limit == null ? 10 : Math.max(1, Math.min(50, limit));
        List<Memory> visible = visible(all(), persona);
        if (visible.isEmpty()) return "Nothing is in long-term memory yet.";
        // The people asked about: their newest facts first (up to half), then the rest as usual.
        List<Memory> theirs = List.of();
        if (about != null && !about.isBlank()) {
            Set<String> who = new java.util.HashSet<>();
            for (String w : about.split(",")) if (!w.isBlank()) who.add(w.strip().toLowerCase(Locale.ROOT));
            theirs = visible.stream().filter(m -> m.about() != null && who.contains(m.about().toLowerCase(Locale.ROOT)))
                    .sorted(Comparator.comparingInt(Memory::id).reversed()).limit(Math.max(1, n / 2)).toList();
        }
        List<Memory> rest = new ArrayList<>(visible);
        rest.removeAll(theirs);
        String found = pick(query, rest, n - theirs.size());
        if (theirs.isEmpty()) return found;
        StringBuilder sb = new StringBuilder();
        for (Memory m : theirs) sb.append(line(m)).append("\n");
        if (!found.startsWith("Nothing")) sb.append(found);
        return sb.toString().strip();
    }

    static String line(Memory m) {
        return "#" + m.id() + (m.about() == null ? "" : " (about " + m.about() + ")") + ": " + m.text();
    }

    private String pick(String query, List<Memory> visible, int n) {
        if (n <= 0 || visible.isEmpty()) return "Nothing more.";
        List<Memory> picked;
        if (query == null || query.isBlank()) {
            picked = visible.stream().sorted(Comparator.comparingInt(Memory::id).reversed()).limit(n).toList();
        } else if ((picked = byMeaning(query, visible, n)) != null) {
            // found by meaning: the closest facts first
        } else {
            Set<String> q = Words.stems(query);
            picked = visible.stream()
                    .filter(m -> Words.score(q, m.text()) > 0)
                    .sorted(Comparator.comparingInt((Memory m) -> -Words.score(q, m.text()))
                            .thenComparing(Comparator.comparingInt(Memory::id).reversed()))
                    .limit(n).toList();
            if (picked.isEmpty()) return "Nothing in memory matches '" + query.strip() + "'.";
        }
        StringBuilder sb = new StringBuilder();
        for (Memory m : picked) sb.append(line(m)).append("\n");
        return sb.toString().strip();
    }

    // ---- for the People page ----------------------------------------------------------------------

    /** The facts about someone, newest first. */
    public synchronized List<Memory> about(String name) {
        String n = name == null ? "" : name.strip();
        return query("WHERE about = ? COLLATE NOCASE ORDER BY id DESC", n);
    }

    /** How many facts each person has (name, lower case -> count). */
    public synchronized Map<String, Integer> counts() {
        Map<String, Integer> out = new HashMap<>();
        for (Memory m : query("WHERE about IS NOT NULL"))
            out.merge(m.about().toLowerCase(Locale.ROOT), 1, Integer::sum);
        return out;
    }

    /** Someone was renamed (or merged) on the People page: their facts follow the name. */
    public synchronized void renamed(String from, String to) {
        if (from == null || from.isBlank() || to == null || to.isBlank() || from.equalsIgnoreCase(to)) return;
        update("UPDATE memories SET about = ? WHERE about = ? COLLATE NOCASE", to, from);
    }

    @Tool(name = "memory_forget", description = "Delete a fact from long-term memory, by its number or by words "
            + "it contains. Use it when the user asks you to forget something or a remembered fact is wrong.")
    public synchronized String forget(
            @ToolParam(description = "The fact's number, from memory_recall", required = false) Integer id,
            @ToolParam(description = "Words the fact contains, if the number isn't known", required = false) String query) {
        List<Memory> all = all();
        if (id != null) {
            Memory m = all.stream().filter(x -> x.id() == id).findFirst().orElse(null);
            if (m == null) return "There's no fact #" + id + ".";
            delete(m.id());
            return "Forgot #" + m.id() + ": " + m.text();
        }
        if (query == null || query.isBlank()) return "Error: give the fact's number or words it contains";
        Set<String> q = Words.stems(query);
        int best = all.stream().mapToInt(m -> Words.score(q, m.text())).max().orElse(0);
        if (best == 0) return "Nothing in memory matches '" + query.strip() + "'.";
        List<Memory> top = all.stream().filter(m -> Words.score(q, m.text()) == best).toList();
        if (top.size() > 1) {
            StringBuilder sb = new StringBuilder("Several facts match; say which number to forget:\n");
            for (Memory m : top) sb.append("#").append(m.id()).append(": ").append(m.text()).append("\n");
            return sb.toString().strip();
        }
        delete(top.get(0).id());
        return "Forgot #" + top.get(0).id() + ": " + top.get(0).text();
    }

    /** The n facts closest in meaning to the query, or null when there's no embedding model to ask. */
    private List<Memory> byMeaning(String query, List<Memory> visible, int n) {
        if (embedder == null) return null;
        Map<Integer, float[]> vecs = vectors(all());
        float[] q = embedOne(QUERY + query.strip());
        if (vecs == null || q == null) return null;
        return visible.stream()
                .filter(m -> vecs.containsKey(m.id()))
                .sorted(Comparator.comparingDouble((Memory m) -> -Embedder.cosine(q, vecs.get(m.id()))))
                .limit(n).toList();
    }


    private float[] embedOne(String text) {
        if (embedder == null) return null;
        float[][] v = embedder.embed(List.of(text));
        return v == null ? null : v[0];
    }

    /**
     * A vector for every fact (id -> vector), making the missing ones in one request and dropping
     * those of facts that are gone. Null when there's no embedding model or it can't be reached.
     */
    private Map<Integer, float[]> vectors(List<Memory> all) {
        if (embedder == null) return null;
        Map<Integer, Vec> kept = new HashMap<>();
        for (Vec v : vecs()) kept.put(v.id(), v);
        List<Memory> missing = all.stream()
                .filter(m -> !kept.containsKey(m.id()) || !kept.get(m.id()).text().equals(m.text())).toList();
        if (!missing.isEmpty()) {
            float[][] made = embedder.embed(missing.stream().map(Memory::text).toList());
            if (made == null) return null;
            for (int i = 0; i < made.length; i++) kept.put(missing.get(i).id(), new Vec(missing.get(i).id(), missing.get(i).text(), made[i]));
        }
        Map<Integer, float[]> out = new HashMap<>();
        List<Vec> keep = new ArrayList<>();
        for (Memory m : all) {
            Vec v = kept.get(m.id());
            out.put(m.id(), v.v());
            keep.add(v);
        }
        for (Memory m : missing) putVec(kept.get(m.id()));                                   // the new ones
        return out;
    }

    private static List<Memory> visible(List<Memory> all, String persona) {
        if (persona == null || persona.isBlank()) return all;
        String p = persona.strip().toLowerCase(Locale.ROOT);
        List<Memory> out = new ArrayList<>();
        for (Memory m : all) if (m.persona() == null || m.persona().equals(p)) out.add(m);
        return out;
    }
}
