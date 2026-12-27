package facet.mcp.tools;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The faces the Facets have seen: a catalog the person reviews and names (the People page), or
 * names by voice ("remember me, I'm Sam": face_remember).
 *
 * Every picture a Facet looks at (camera_look, the app's webcam through POST /faces/identify)
 * goes through YuNet (finds faces) and SFace (a 128-number fingerprint per face, both OpenCV
 * models in faces/ under the data folder). A face that matches someone adds to them; a clear new
 * one starts an unnamed entry, to be named later: any that could be known again, unless it's small
 * or unclear and nearly matches someone (mostly them, at a bad angle). When someone asked who is
 * here that one is kept too, so whoever the Facet points out can be named. Each fingerprint a person is known by is a
 * "shot", kept with a small cropped picture of that face (its reference picture) so the People
 * page can show what each was learned from, and a wrong one can be removed or moved to the right
 * person. No whole pictures are kept. The faces in the last look are remembered for LAST_KEEP so
 * face_remember can name one. Things the finder takes for a face (a picture, a lamp) can be marked as not a
 * face on the People page: whatever looks like one of those from then on isn't seen at all. Unnamed entries not seen for UNNAMED_KEEP are dropped.
 */
@Service
public class FaceIndex {

    private static final Logger log = LoggerFactory.getLogger(FaceIndex.class);
    static final double SAME = 0.363;            // SFace cosine: the same person at or above (OpenCV's figure)
    static final double NEW_SHOT_BELOW = 0.75;   // a match this unlike the shots so far is worth keeping
    static final double STRANGER_BELOW = 0.25;   // less like anyone known than this: someone new for sure
    static final float NEW_SCORE = 0.9f;         // a clear face: the finder is sure of it
    static final int NEW_MIN_PX = 64;            // and it's big
    static final float NAME_SCORE = 0.6f;        // the least a face can be and still be known again
    static final int NAME_MIN_PX = 40;
    static final double NOT_FACE = 0.5;          // this like something marked "not a face", and more than like anyone: it isn't one
    static final int MAX_NOT_FACES = 300;
    static final int MAX_SHOTS = 20, MAX_ENTRIES = 300;
    static final Duration LAST_KEEP = Duration.ofMinutes(3), UNNAMED_KEEP = Duration.ofDays(30);

    /** One fingerprint a person is known by, and its reference picture (file; 0: none). */
    public static class Shot {
        public float[] v;
        public long at;
        public int px;                           // the face's size in the picture
        public String from = "";                 // the Facet or camera that saw it
        public int file;
    }

    /** One person in the catalog: named or not yet. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Person {
        public int id;
        public String name;                      // null: not named yet
        public List<Shot> shots = new ArrayList<>();
        public List<float[]> samples;            // older catalogs: fingerprints without pictures
        public long first, last;
        public int seen;
    }

    /** A face in a picture: who (if known), the catalog entry, where in the picture. */
    public record Seen(Integer id, String name, double score, String where, int px, boolean known, double[] box) {}
    // box: the face in the picture, {x, y, w, h} as shares of its width and height (to show or crop it).

    private final Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final List<Person> people = new ArrayList<>();
    /** Marked "not a face": id -> its fingerprint. */
    private final Map<Integer, float[]> notFaces = new LinkedHashMap<>();
    private FaceDetectorYN finder;
    private FaceRecognizerSF prints;
    private boolean tried, ok, said;
    private List<Seen> last = List.of();
    /** For each face of the last look (same order): its fingerprint if it wasn't kept (too small or
     *  unclear for the catalog on its own), so the user naming it can still add it; null if kept. */
    private List<Print> lastPrints = List.of();
    private long lastAt;
    private record Print(float[] v, Mat aligned, int px, float sure) {}

    private final facet.mcp.hub.Db db;

    @Autowired
    public FaceIndex(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this.dir = Path.of(dataDir, "faces");          // the models; the catalog is in the database
        this.db = facet.mcp.hub.Db.at(dataDir);
        if (!db.movedIn("faces/people.json")) { moveIn(); loadNotFaces(); }
        else load();
    }

    /** faces/people.json and its pictures (faces/thumbs), once: into the database. */
    private void moveIn() {
        Path f = dir.resolve("people.json");
        if (Files.exists(f)) {
            try { people.addAll(json.readValue(f.toFile(), new TypeReference<List<Person>>() {})); }
            catch (Exception e) { log.warn("Couldn't read the face catalog: {}", e.getMessage()); }
        }
        for (Person p : people) upgrade(p);
        saveAll();
        for (Person p : people) for (Shot s : p.shots) {
            Path pic = dir.resolve("thumbs").resolve(p.id + "-" + s.file + ".jpg");
            if (s.file > 0 && Files.exists(pic)) {
                try { putImage(p.id, s.file, Files.readAllBytes(pic)); } catch (Exception e) { s.file = 0; }
            }
        }
        db.markMovedIn("faces/people.json", f);
        Path thumbs = dir.resolve("thumbs");
        if (Files.isDirectory(thumbs)) {
            try { Files.move(thumbs, dir.resolve("thumbs.migrated"), StandardCopyOption.REPLACE_EXISTING); } catch (Exception ignored) { }
        }
    }

    private void load() {
        synchronized (db) {
            try (var st = db.conn().createStatement()) {
                Map<Integer, Person> byId = new java.util.LinkedHashMap<>();
                try (var r = st.executeQuery("SELECT id, name, first, last, seen FROM people ORDER BY id")) {
                    while (r.next()) {
                        Person p = new Person();
                        p.id = r.getInt(1); p.name = r.getString(2); p.first = r.getLong(3); p.last = r.getLong(4); p.seen = r.getInt(5);
                        byId.put(p.id, p);
                    }
                }
                try (var r = st.executeQuery("SELECT person, file, at, px, src, v FROM shots ORDER BY id")) {
                    while (r.next()) {
                        Person p = byId.get(r.getInt(1));
                        if (p == null) continue;
                        Shot s = new Shot();
                        s.file = r.getInt(2); s.at = r.getLong(3); s.px = r.getInt(4); s.from = r.getString(5);
                        s.v = facet.mcp.hub.Db.floats(r.getBytes(6));
                        p.shots.add(s);
                    }
                }
                people.addAll(byId.values());
            } catch (java.sql.SQLException e) {
                log.warn("Couldn't read the face catalog: {}", e.getMessage());
            }
        }
        loadNotFaces();
    }

    private void loadNotFaces() {
        notFaces.clear();
        synchronized (db) {
            try (var st = db.conn().createStatement(); var r = st.executeQuery("SELECT id, v FROM not_faces ORDER BY id")) {
                while (r.next()) notFaces.put(r.getInt(1), facet.mcp.hub.Db.floats(r.getBytes(2)));
            } catch (java.sql.SQLException e) {
                log.warn("Couldn't read what isn't a face: {}", e.getMessage());
            }
        }
    }

    /** How like something marked "not a face" a fingerprint is (-1: nothing marked). */
    private double likeNotFace(float[] v) { return notFaces.values().stream().mapToDouble(n -> dot(v, n)).max().orElse(-1); }

    /** Peer sync (hub.Sync): changes the tables under the catalog's lock, then reads them again,
     *  so a save from memory can't undo them. */
    public synchronized void syncApply(Runnable change) {
        change.run();
        people.clear();
        last = List.of();
        lastPrints = List.of();
        load();
    }

    /** An older entry: its fingerprints become shots; the first takes its one thumbnail. */
    private void upgrade(Person p) {
        if (p.samples == null) return;
        Path old = dir.resolve("thumbs").resolve(p.id + ".jpg");
        for (float[] v : p.samples) {
            Shot s = new Shot();
            s.v = v;
            s.at = p.first;
            if (p.shots.isEmpty() && Files.exists(old)) {
                s.file = 1;
                try { Files.move(old, shotPath(p.id, 1), StandardCopyOption.REPLACE_EXISTING); } catch (Exception e) { s.file = 0; }
            }
            p.shots.add(s);
        }
        p.samples = null;
        save();
    }

    /** The models loaded (once): false when they or OpenCV aren't there. */
    public synchronized boolean ready() {
        if (tried) return ok;
        Path det = dir.resolve("face_detection_yunet_2023mar.onnx"), rec = dir.resolve("face_recognition_sface_2021dec.onnx");
        if (!Files.exists(det) || !Files.exists(rec)) {      // on their way (config.Downloads), or not coming
            if (!said) log.warn("Face recognition is off until {} and {} are in {}", det.getFileName(), rec.getFileName(), dir);
            said = true;
            return false;
        }
        tried = true;
        try {
            nu.pattern.OpenCV.loadLocally();
            finder = FaceDetectorYN.create(det.toString(), "", new Size(320, 320), 0.7f, 0.3f, 50);
            prints = FaceRecognizerSF.create(rec.toString(), "");
            ok = true;
            log.info("Face recognition on: {} in the catalog", people.size());
        } catch (Throwable t) {
            log.warn("Face recognition is off: {}", t.toString());
        }
        return ok;
    }

    public List<Seen> identify(byte[] jpeg) { return identify(jpeg, ""); }

    /** The faces in a JPEG, matched against the catalog and added to it. from: the Facet or camera. */
    public synchronized List<Seen> identify(byte[] jpeg, String from) { return faces(jpeg, from, Keep.SEEN); }

    /** The same for a look somebody asked for: an unsure face is kept as well, so whoever is
     *  pointed out is on the People page to be named. */
    public synchronized List<Seen> identifyAsked(byte[] jpeg, String from) { return faces(jpeg, from, Keep.ASKED); }

    /** Keeps the people in another camera's picture too (someone only it can see); the last look
     *  stays the one the Facet was shown. */
    public synchronized List<Seen> alsoSeen(byte[] jpeg, String from) {
        List<Seen> l = last;
        List<Print> lp = lastPrints;
        long at = lastAt;
        List<Seen> out = faces(jpeg, from, Keep.ASKED);
        last = l;
        lastPrints = lp;
        lastAt = at;
        return out;
    }

    /** What a look adds to the catalog: nothing, new faces, or also ones that may be someone known. */
    private enum Keep { NOTHING, SEEN, ASKED }

    /** Whether a face nobody matches starts an entry of its own. score: how like the nearest one. */
    static boolean startsEntry(boolean asked, int px, float sure, double score) {
        if (sure >= NEW_SCORE && px >= NEW_MIN_PX) return true;
        return sure >= NAME_SCORE && px >= NAME_MIN_PX && (asked || score < STRANGER_BELOW);
    }

    /** The same, only looking: nothing is added to the catalog, and it isn't the last look
     *  (CameraTool compares what a room's cameras see before it picks one). */
    public synchronized List<Seen> peek(byte[] jpeg) { return faces(jpeg, "", Keep.NOTHING); }

    private List<Seen> faces(byte[] jpeg, String from, Keep what) {
        boolean keep = what != Keep.NOTHING;
        if (!ready()) return List.of();
        Mat img = Imgcodecs.imdecode(new MatOfByte(jpeg), Imgcodecs.IMREAD_COLOR);
        if (img.empty()) return List.of();
        finder.setInputSize(new Size(img.cols(), img.rows()));
        Mat found = new Mat();
        finder.detect(img, found);
        List<Seen> out = new ArrayList<>();
        List<Print> unkept = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < found.rows(); i++) {
            float[] r = new float[15];
            found.get(i, 0, r);
            int px = (int) Math.min(r[2], r[3]);
            float sure = r[14];
            Mat aligned = new Mat(), feat = new Mat();
            prints.alignCrop(img, found.row(i), aligned);
            prints.feature(aligned, feat);
            float[] v = new float[128];
            feat.get(0, 0, v);
            normalize(v);
            Person best = null;
            double score = -1;
            for (Person p : people) {
                for (Shot s : p.shots) {
                    double c = dot(v, s.v);
                    if (c > score) { score = c; best = p; }
                }
            }
            double not = likeNotFace(v);
            if (not >= NOT_FACE && not > score) continue;                        // seen before, and it isn't a face
            double cx = (r[0] + r[2] / 2) / img.cols();
            double[] box = { r[0] / img.cols(), r[1] / img.rows(), r[2] / img.cols(), r[3] / img.rows() };
            String where = cx < 0.33 ? "on the left" : cx > 0.67 ? "on the right" : "in the middle";
            boolean clear = sure >= NEW_SCORE && px >= NEW_MIN_PX;
            Person p = null;
            if (best != null && score >= SAME) {
                p = best;
                if (keep && score < NEW_SHOT_BELOW && p.shots.size() < MAX_SHOTS && clear) addShot(p, v, aligned, px, from, now);
            } else if (keep && startsEntry(what == Keep.ASKED, px, sure, score) && people.size() < MAX_ENTRIES) {
                p = new Person();
                p.id = people.stream().mapToInt(x -> x.id).max().orElse(0) + 1;
                p.first = now;
                people.add(p);
                addShot(p, v, aligned, px, from, now);
            }
            if (keep && p != null) { p.last = now; p.seen++; }
            out.add(new Seen(p == null ? null : p.id, p == null ? null : p.name, Math.max(score, 0), where, px,
                    p != null && p.seen > 1, box));
            unkept.add(p == null ? new Print(v, aligned, px, sure) : null);
        }
        if (!keep) return out;
        last = out;
        lastPrints = unkept;
        lastAt = now;
        save();
        return out;
    }

    /** For the model: "People you see: Sam (on the left), someone you don't know (in the middle)." */
    public static String describe(List<Seen> seen) {
        if (seen.isEmpty()) return "Nobody's face is in view.";
        return "People you see: " + seen.stream().map(s -> (s.name() != null ? s.name()
                : s.known() ? "someone you've seen before but don't know the name of"
                : s.id() == null ? "someone too far away or unclear to recognize (they could come closer)" : "someone you don't know")
                + (seen.size() > 1 ? " (" + s.where() + ")" : "")).collect(Collectors.joining(", ")) + ".";
    }

    /** With several people there, asking who the unknown one is gets nowhere: said after describe().
     *  others: people seen besides these. */
    public static String group(List<Seen> seen, int others) {
        return seen.size() + others < 2 || (others == 0 && seen.stream().allMatch(s -> s.name() != null)) ? ""
                : " Don't ask who anyone is: new faces are kept on the People page, to be named later.";
    }

    // ---- tools ---------------------------------------------------------------------------------

    @Tool(name = "face_remember", description = "Remember the name of a person you just saw (after a look): use it "
            + "when the user tells you who they are or who that is ('I'm Sam', 'that's my sister Ana'). Each time "
            + "adds to how well you'll know them.")
    public synchronized String remember(@ToolParam(description = "Their name") String name,
                                        @ToolParam(description = "Where they were in the picture when there were several: "
                                                + "left, middle or right", required = false) String where) {
        if (name == null || name.isBlank() || name.length() > 40) return "Say their name.";
        if (System.currentTimeMillis() - lastAt > LAST_KEEP.toMillis() || last.isEmpty())
            return "Look first, then say who it is.";
        // Every face of the last look counts, kept in the catalog or not: naming "the unnamed one"
        // when another face was too small to keep would name the wrong person.
        List<Integer> pick = new ArrayList<>();
        for (int i = 0; i < last.size(); i++) pick.add(i);
        if (where != null && !where.isBlank()) {
            String w = where.toLowerCase(Locale.ROOT).replace("center", "middle");
            String side = w.contains("left") ? "left" : w.contains("right") ? "right" : w.contains("middle") ? "middle" : "";
            if (side.isEmpty()) return "Say where they are: left, middle or right.";
            pick = pick.stream().filter(k -> last.get(k).where().contains(side)).toList();
            if (pick.isEmpty()) return "Nobody was " + (side.equals("middle") ? "in the middle" : "on the " + side)
                    + ". " + describe(last);
        }
        if (pick.size() > 1) {
            List<Integer> unnamed = pick.stream().filter(k -> last.get(k).name() == null).toList();
            if (unnamed.size() == 1) pick = unnamed;
        }
        if (pick.size() > 1) return "There are several people there: say where this one is (left, middle or right). " + describe(last);
        int i = pick.get(0);
        Seen seen = last.get(i);
        if (seen.id() == null) {
            // Not in the catalog yet (small or unclear): kept now that the user has said who it is,
            // unless it's too poor to know again.
            Print pr = i < lastPrints.size() ? lastPrints.get(i) : null;
            if (pr == null || pr.px() < NAME_MIN_PX || pr.sure() < NAME_SCORE || people.size() >= MAX_ENTRIES)
                return "Their face was too small or unclear to remember: ask them to come closer, and look again.";
            long now = System.currentTimeMillis();
            Person np = new Person();
            np.id = people.stream().mapToInt(x -> x.id).max().orElse(0) + 1;
            np.first = np.last = now;
            np.seen = 1;
            people.add(np);
            addShot(np, pr.v(), pr.aligned(), pr.px(), "named by the user", now);
            List<Seen> upd = new ArrayList<>(last);
            upd.set(i, new Seen(np.id, null, seen.score(), seen.where(), seen.px(), false, seen.box()));
            last = upd;
            List<Print> lp = new ArrayList<>(lastPrints);
            lp.set(i, null);
            lastPrints = lp;
            seen = upd.get(i);
        }
        Person p = byId(seen.id()).orElse(null);
        if (p == null) return "Look again first.";
        if (p.name != null && !p.name.equalsIgnoreCase(name.trim()))
            return "That face is already known as " + p.name + ". If that's wrong, it can be changed on the People page.";
        String said = name(p.id, name.trim());
        return said.startsWith("Named") ? "Got it: that's " + name.trim() + "." : said;
    }

    @Tool(name = "face_list", description = "List the people whose faces you know, and how many faces are waiting "
            + "to be named. It doesn't look at anyone: when someone asks whether you recognize them or who is here, look first.")
    public synchronized String list() {
        List<Person> named = people.stream().filter(p -> p.name != null).sorted(Comparator.comparing(p -> p.name)).toList();
        long unnamed = people.stream().filter(p -> p.name == null).count();
        String who = named.isEmpty() ? "You don't know anyone's face yet."
                : "You know: " + named.stream().map(p -> p.name).collect(Collectors.joining(", ")) + ".";
        return who + (unnamed > 0 ? " " + unnamed + " face" + (unnamed == 1 ? " is" : "s are") + " waiting for a name (the People page)." : "");
    }

    @Tool(name = "face_forget", description = "Forget a person's face (when they ask you to).")
    public synchronized String forget(@ToolParam(description = "Their name") String name) {
        Optional<Person> p = people.stream().filter(x -> x.name != null && x.name.equalsIgnoreCase(name == null ? "" : name.trim())).findFirst();
        if (p.isEmpty()) return "You don't know anyone called " + name + ".";
        remove(p.get().id);
        return "Forgotten: " + p.get().name + ".";
    }


    /** What a picture added by hand came to: said aloud on the People page; ask = say who it is. */
    public record Added(String said, String name, boolean added, boolean ask) {}

    /**
     * A picture added by hand (the People page: the webcam or a file). The biggest face in it is
     * matched against the catalog first:
     *   someone named      "That's Sam": kept only if it's a new look (as for the automatic ones:
     *                      not easily recognized from the pictures they have), else "already in the catalog".
     *   nobody, or a face seen before without a name: without a name, ask for one; with a name,
     *                      the face gets it (a new person, or the unnamed entry named).
     * With a name that isn't who the face matches, it's refused: "That looks like Ana, not Sam."
     */
    public synchronized Added enroll(byte[] jpeg, String name, String from) {
        if (!ready()) return new Added("Face recognition is off on the tool server.", null, false, false);
        String n = clean(name);
        Mat img = Imgcodecs.imdecode(new MatOfByte(jpeg), Imgcodecs.IMREAD_COLOR);
        if (img.empty()) return new Added("That isn't a picture.", null, false, false);
        finder.setInputSize(new Size(img.cols(), img.rows()));
        Mat found = new Mat();
        finder.detect(img, found);
        int pick = -1;
        float[] r = new float[15], best = null;
        for (int i = 0; i < found.rows(); i++) {
            found.get(i, 0, r);
            if (best == null || Math.min(r[2], r[3]) > Math.min(best[2], best[3])) { best = r.clone(); pick = i; }
        }
        if (pick < 0) return new Added("No face in that picture.", null, false, false);
        int px = (int) Math.min(best[2], best[3]);
        if (px < 48) return new Added("The face is too small: come closer, or use a bigger picture.", null, false, false);
        Mat aligned = new Mat(), feat = new Mat();
        prints.alignCrop(img, found.row(pick), aligned);
        prints.feature(aligned, feat);
        float[] v = new float[128];
        feat.get(0, 0, v);
        normalize(v);
        Person match = null;
        double score = -1;
        for (Person x : people) for (Shot sh : x.shots) {
            double c = dot(v, sh.v);
            if (c > score) { score = c; match = x; }
        }
        if (match != null && score < SAME) match = null;
        long now = System.currentTimeMillis();
        if (match != null && match.name != null) {
            if (!n.isEmpty() && !n.equalsIgnoreCase(match.name))
                return new Added("That looks like " + match.name + ", not " + n + ", so it wasn't added.", match.name, false, false);
            final Person m = match;
            double like = m.shots.stream().mapToDouble(sh -> dot(v, sh.v)).max().orElse(-1);
            m.last = now;
            if (like >= NEW_SHOT_BELOW) { save(); return new Added("That's " + m.name + ": already in the catalog, and this picture adds nothing new.", m.name, false, false); }
            if (m.shots.size() >= MAX_SHOTS) return new Added("That's " + m.name + ", who has as many pictures as they can.", m.name, false, false);
            addShot(m, v, aligned, px, from, now);
            save();
            return new Added("That's " + m.name + ": kept as a new look.", m.name, true, false);
        }
        if (n.isEmpty()) return new Added(match != null ? "That face was seen before, but nobody's named it: who is it?"
                : "No match in the catalog: who is it?", null, false, true);
        if (match != null) {                                   // seen before, unnamed: it's them
            if (match.shots.size() < MAX_SHOTS && score < NEW_SHOT_BELOW) addShot(match, v, aligned, px, from, now);
            String said = name(match.id, n);
            return new Added(said.startsWith("Named") ? "Recognized that face from before: it's " + n + " now." : said, n, true, false);
        }
        Person named = people.stream().filter(x -> x.name != null && x.name.equalsIgnoreCase(n)).findFirst().orElse(null);
        if (named != null) {                                   // the name's known but this face doesn't match them
            if (named.shots.size() >= MAX_SHOTS) return new Added(n + " has as many pictures as they can: remove one first.", n, false, false);
            addShot(named, v, aligned, px, from, now);
            save();
            return new Added("Added, though it doesn't look like " + n + "'s other pictures: check it's them.", n, true, false);
        }
        if (people.size() >= MAX_ENTRIES) return new Added("The catalog is full.", null, false, false);
        Person p = new Person();
        p.id = people.stream().mapToInt(x -> x.id).max().orElse(0) + 1;
        p.name = n;
        p.first = now;
        p.last = now;
        people.add(p);
        addShot(p, v, aligned, px, from, now);
        save();
        return new Added("Added " + n + " to the catalog.", n, true, false);
    }

    /** The names it knows. */
    public synchronized List<String> names() {
        return people.stream().map(p -> p.name).filter(java.util.Objects::nonNull).toList();
    }

    /** The name of the entry with this id (null: no such entry, or unnamed). */
    public synchronized String nameOf(int id) { return byId(id).map(p -> p.name).orElse(null); }

    /** Whether someone by this name is in the catalog. */
    public synchronized boolean knows(String name) {
        String n = clean(name);
        return !n.isEmpty() && people.stream().anyMatch(p -> p.name != null && p.name.equalsIgnoreCase(n));
    }

    // ---- the catalog, for the People page ---------------------------------------------------------

    /** Every entry, newest first, with its shots (without the fingerprints). */
    public synchronized List<Map<String, Object>> catalog() {
        prune();
        return people.stream().sorted(Comparator.comparingLong((Person p) -> p.last).reversed()).map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.id);
            m.put("name", p.name);
            m.put("seen", p.seen);
            m.put("first", p.first);
            m.put("last", p.last);
            m.put("cover", cover(p).map(s -> s.file).orElse(0));
            m.put("shots", p.shots.stream().map(s -> {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("file", s.file);
                o.put("at", s.at);
                o.put("px", s.px);
                o.put("from", s.from);
                return o;
            }).toList());
            return m;
        }).collect(Collectors.toList());
    }

    /** The person's best picture (the biggest face). */
    public synchronized Optional<byte[]> thumbnail(int id) {
        return byId(id).flatMap(this::cover).flatMap(s -> shotImage(id, s.file));
    }

    public Optional<byte[]> shotImage(int id, int file) {
        if (file <= 0) return Optional.empty();
        synchronized (db) {
            try (var p = db.conn().prepareStatement("SELECT jpeg FROM face_images WHERE person = ? AND file = ?")) {
                p.setInt(1, id);
                p.setInt(2, file);
                try (var r = p.executeQuery()) { return r.next() ? Optional.of(r.getBytes(1)) : Optional.empty(); }
            } catch (java.sql.SQLException e) {
                return Optional.empty();
            }
        }
    }

    private void putImage(int id, int file, byte[] jpeg) {
        sql("INSERT OR REPLACE INTO face_images (person, file, jpeg) VALUES (?, ?, ?)", id, file, jpeg);
    }

    /** A picture now belongs to someone else (moved or merged): false if it couldn't be moved. */
    private boolean moveImage(int fromId, int fromFile, int toId, int toFile) {
        return sql("UPDATE face_images SET person = ?, file = ? WHERE person = ? AND file = ?", toId, toFile, fromId, fromFile) > 0;
    }

    private int sql(String q, Object... args) {
        synchronized (db) {
            try (var p = db.conn().prepareStatement(q)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                return p.executeUpdate();
            } catch (java.sql.SQLException e) {
                log.warn("Face catalog: {}", e.getMessage());
                return 0;
            }
        }
    }

    /** Names (or renames) an entry; a name another entry has merges the two (the same person). "" unnames it. */
    public synchronized String name(int id, String name) {
        Person p = byId(id).orElse(null);
        if (p == null) return "No such face.";
        String n = clean(name);
        if (n.isEmpty()) { p.name = null; save(); return "Named: (nobody yet)."; }
        Person other = people.stream().filter(x -> x != p && x.name != null && x.name.equalsIgnoreCase(n)).findFirst().orElse(null);
        if (other != null) { merge(p, other); return "Named " + other.name + " (the same person as before: merged)."; }
        p.name = n;
        save();
        return "Named " + n + ".";
    }

    public synchronized boolean remove(int id) {
        Person p = byId(id).orElse(null);
        if (p == null) return false;
        for (Shot s : p.shots) deleteShotFile(id, s.file);
        people.remove(p);
        save();
        return true;
    }

    /** Drops one shot (a wrong or poor reference picture); the last one drops the person. */
    public synchronized String removeShot(int id, int file) {
        Person p = byId(id).orElse(null);
        Shot s = p == null ? null : p.shots.stream().filter(x -> x.file == file).findFirst().orElse(null);
        if (s == null) return "No such picture.";
        p.shots.remove(s);
        deleteShotFile(id, file);
        if (p.shots.isEmpty()) { people.remove(p); save(); return "Removed (that was the last picture, so the face is gone)."; }
        save();
        return "Removed.";
    }

    /**
     * What the finder took for a face isn't one: the entry (file null: all its pictures) or one picture of it goes, and
     * whatever looks like it isn't seen as a face any more. Unnamed entries that look like it go along.
     */
    public synchronized String notFace(int id, Integer file) {
        Person p = byId(id).orElse(null);
        if (p == null) return "No such face.";
        List<Shot> wrong = p.shots.stream().filter(s -> file == null || s.file == file).toList();
        if (wrong.isEmpty()) return "No such picture.";
        long now = System.currentTimeMillis();
        for (Shot s : wrong) reject(p, s, now);
        p.shots.removeAll(wrong);
        if (p.shots.isEmpty()) people.remove(p);
        int more = 0;
        for (Person x : new ArrayList<>(people)) {
            if (x == p || x.name != null || !x.shots.stream().allMatch(s -> wrong.stream().anyMatch(w -> dot(s.v, w.v) >= NOT_FACE))) continue;
            for (Shot s : x.shots) reject(x, s, now);
            people.remove(x);
            more++;
        }
        sql("DELETE FROM not_faces WHERE id NOT IN (SELECT id FROM not_faces ORDER BY at DESC, id DESC LIMIT ?)", MAX_NOT_FACES);
        loadNotFaces();
        last = List.of();
        lastPrints = List.of();
        save();
        return "Marked as not a face" + (more == 0 ? "." : ", with " + more + " more like it.");
    }

    private void reject(Person p, Shot s, long now) {
        sql("INSERT INTO not_faces (at, src, v, jpeg) VALUES (?, ?, ?, ?)", now, s.from, facet.mcp.hub.Db.blob(s.v), shotImage(p.id, s.file).orElse(null));
    }

    /** What was marked as not a face, newest first (for the People page). */
    public List<Map<String, Object>> notFaces() {
        List<Map<String, Object>> out = new ArrayList<>();
        synchronized (db) {
            try (var st = db.conn().createStatement();
                 var r = st.executeQuery("SELECT id, at, src, jpeg IS NOT NULL FROM not_faces ORDER BY at DESC, id DESC")) {
                while (r.next()) out.add(Map.of("id", r.getInt(1), "at", r.getLong(2), "from", r.getString(3) == null ? "" : r.getString(3), "picture", r.getBoolean(4)));
            } catch (java.sql.SQLException e) {
                log.warn("Couldn't read what isn't a face: {}", e.getMessage());
            }
        }
        return out;
    }

    public Optional<byte[]> notFaceImage(int id) {
        synchronized (db) {
            try (var p = db.conn().prepareStatement("SELECT jpeg FROM not_faces WHERE id = ?")) {
                p.setInt(1, id);
                try (var r = p.executeQuery()) { return r.next() ? Optional.ofNullable(r.getBytes(1)) : Optional.empty(); }
            } catch (java.sql.SQLException e) {
                return Optional.empty();
            }
        }
    }

    /** It was a face after all: seen again from the next look on. */
    public synchronized boolean faceAfterAll(int id) {
        boolean gone = sql("DELETE FROM not_faces WHERE id = ?", id) > 0;
        loadNotFaces();
        return gone;
    }

    /** Moves one shot to someone else: by name (a new person if nobody has it), or to an entry by id. */
    public synchronized String moveShot(int id, int file, String toName, Integer toId) {
        Person from = byId(id).orElse(null);
        Shot s = from == null ? null : from.shots.stream().filter(x -> x.file == file).findFirst().orElse(null);
        if (s == null) return "No such picture.";
        Person to = toId != null ? byId(toId).orElse(null) : null;
        String n = clean(toName);
        if (to == null && !n.isEmpty()) to = people.stream().filter(x -> x.name != null && x.name.equalsIgnoreCase(n)).findFirst().orElse(null);
        if (to == null) {
            if (n.isEmpty()) return "Say who it is.";
            to = new Person();
            to.id = people.stream().mapToInt(x -> x.id).max().orElse(0) + 1;
            to.name = n;
            to.first = s.at;
            to.last = s.at;
            to.seen = 1;
            people.add(to);
        }
        if (to == from) return "That's already them.";
        if (to.shots.size() >= MAX_SHOTS) return to.name + " has as many pictures as they can: remove one first.";
        from.shots.remove(s);
        int nf = nextFile(to);
        if (s.file > 0) s.file = moveImage(from.id, s.file, to.id, nf) ? nf : 0;
        to.shots.add(s);
        if (from.shots.isEmpty()) people.remove(from);
        save();
        return "Moved to " + (to.name == null ? "that face" : to.name) + ".";
    }

    private void merge(Person from, Person into) {
        for (Shot s : new ArrayList<>(from.shots)) {
            if (into.shots.size() >= MAX_SHOTS) { deleteShotFile(from.id, s.file); continue; }
            int nf = nextFile(into);
            if (s.file > 0) s.file = moveImage(from.id, s.file, into.id, nf) ? nf : 0;
            into.shots.add(s);
        }
        into.seen += from.seen;
        into.first = Math.min(into.first, from.first);
        into.last = Math.max(into.last, from.last);
        people.remove(from);
        last = last.stream().map(x -> x.id() != null && x.id() == from.id ? new Seen(into.id, into.name, x.score(), x.where(), x.px(), true, x.box()) : x).toList();
        save();
    }

    // ---- inside ----------------------------------------------------------------------------------

    private Optional<Person> byId(int id) { return people.stream().filter(p -> p.id == id).findFirst(); }

    private Optional<Shot> cover(Person p) {
        return p.shots.stream().filter(s -> s.file > 0).max(Comparator.comparingInt(s -> s.px));
    }

    private Path shotPath(int id, int file) { return dir.resolve("thumbs").resolve(id + "-" + file + ".jpg"); }

    private static int nextFile(Person p) { return p.shots.stream().mapToInt(s -> s.file).max().orElse(0) + 1; }

    private void deleteShotFile(int id, int file) {
        if (file > 0) sql("DELETE FROM face_images WHERE person = ? AND file = ?", id, file);
    }

    private void addShot(Person p, float[] v, Mat aligned, int px, String from, long now) {
        Shot s = new Shot();
        s.v = v;
        s.at = now;
        s.px = px;
        s.from = from == null ? "" : from;
        s.file = nextFile(p);
        try {
            MatOfByte jpg = new MatOfByte();
            Imgcodecs.imencode(".jpg", aligned, jpg);
            putImage(p.id, s.file, jpg.toArray());
        } catch (Exception e) {
            log.warn("Couldn't save a face picture: {}", e.getMessage());
            s.file = 0;
        }
        p.shots.add(s);
    }

    private static String clean(String name) {
        String n = name == null ? "" : name.replaceAll("[\"\\n\\r]", "").trim();
        return n.length() > 40 ? n.substring(0, 40) : n;
    }

    private void prune() {
        long now = System.currentTimeMillis();
        List<Person> old = people.stream().filter(p -> p.name == null && now - p.last > UNNAMED_KEEP.toMillis()).toList();
        for (Person p : old) remove(p.id);
    }

    private void save() { saveAll(); }

    /** The catalog's people and fingerprints, in one transaction (the pictures are kept as they're added). */
    private void saveAll() {
        synchronized (db) {
            var c = db.conn();
            try {
                c.setAutoCommit(false);
                try (var st = c.createStatement()) { st.executeUpdate("DELETE FROM shots"); st.executeUpdate("DELETE FROM people"); }
                try (var pp = c.prepareStatement("INSERT INTO people (id, name, first, last, seen) VALUES (?, ?, ?, ?, ?)");
                     var sp = c.prepareStatement("INSERT INTO shots (person, file, at, px, src, v) VALUES (?, ?, ?, ?, ?, ?)")) {
                    for (Person p : people) {
                        pp.setInt(1, p.id); pp.setString(2, p.name); pp.setLong(3, p.first); pp.setLong(4, p.last); pp.setInt(5, p.seen);
                        pp.addBatch();
                        for (Shot s : p.shots) {
                            sp.setInt(1, p.id); sp.setInt(2, s.file); sp.setLong(3, s.at); sp.setInt(4, s.px); sp.setString(5, s.from);
                            sp.setBytes(6, facet.mcp.hub.Db.blob(s.v));
                            sp.addBatch();
                        }
                    }
                    pp.executeBatch();
                    sp.executeBatch();
                }
                // Pictures of people or shots no longer here go too.
                try (var st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM face_images WHERE NOT EXISTS (SELECT 1 FROM shots s WHERE s.person = face_images.person AND s.file = face_images.file)");
                }
                c.commit();
            } catch (Exception e) {
                try { c.rollback(); } catch (Exception ignored) { }
                log.warn("Couldn't save the face catalog: {}", e.getMessage());
            } finally {
                try { c.setAutoCommit(true); } catch (Exception ignored) { }
            }
        }
    }

    static void normalize(float[] v) {
        double n = 0;
        for (float x : v) n += x * x;
        n = Math.sqrt(n);
        if (n > 0) for (int i = 0; i < v.length; i++) v[i] /= n;
    }

    static double dot(float[] a, float[] b) {
        double d = 0;
        for (int i = 0; i < a.length; i++) d += a[i] * b[i];
        return d;
    }
}
