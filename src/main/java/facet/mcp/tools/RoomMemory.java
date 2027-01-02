package facet.mcp.tools;

import facet.mcp.hub.Db;
import facet.mcp.hub.Sync;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What the rooms look like, remembered. Every so often each camera that's switched on for it takes
 * one still; the vision model describes the room and says where the things in it are; the words are
 * kept (room_cams, room_things in facet.db) and the picture isn't. Personas ask with describe_room
 * and find_object.
 *
 * Every camera is off until someone switches it on (POST /rooms, the app's Integrations page), and
 * switching one off forgets what it saw. People are left out of what's kept.
 *
 * The same thing is known again by where it is in the picture, since the model words it differently
 * each time ("mini fridge", "refrigerator") but puts it in the same spot. A thing with the same name
 * that is gone from one spot and stays in another has moved. When next to nothing is where it was,
 * the camera itself was moved: a new "epoch", and nothing from before counts as having moved.
 */
@Service
public class RoomMemory {

    private static final Logger log = LoggerFactory.getLogger(RoomMemory.class);

    static final long QUIET = Duration.ofMinutes(2).toMillis();      // no look this soon after someone spoke
    static final long KEEP = Duration.ofDays(30).toMillis();         // a thing not seen this long is forgotten
    static final int MAX_THINGS = 25;
    static final double LIKE = 0.80;                                 // qwen3-embed: "fridge"/"mini fridge" .86, "seat"/"doorway" .74
    static final int DARK = 10;                                      // average brightness (0-255) not worth a look

    static final String ASK = """
            This is a still from a fixed camera in a house. Describe the room itself so it can be remembered, not the people in it.
            Answer with JSON only: {"usable": true or false (false when it is too dark, blurred or blocked to tell), \
            "summary": "two or three plain sentences: what kind of space it is and what is where", \
            "objects": [{"name": "short everyday name", "where": "where it is, relative to other things in the room, never to the picture or frame", \
            "look": "colour or detail that tells it apart", "box": [left, top, right, bottom] in thousandths of the picture}]}
            Up to 25 objects, the ones someone might ask about first (things that get moved or mislaid, then furniture). \
            Only list what you can clearly see; leave out anything you are guessing at. \
            Do not mention people, faces, or text on screens and papers.""";

    /** One thing in one look. box: left, top, right, bottom in thousandths of the picture. */
    record Thing(String name, String where, String look, int[] box) {}
    record Look(boolean usable, String summary, List<Thing> things) {}
    /** A camera switched on: when it last had a usable look (0: not yet), what it showed, and what went wrong since. */
    record Cam(String camera, String room, long at, String summary, int epoch, String note) {}
    /** A thing at a spot: names holds each name it was given, newest first. */
    record Spot(long id, String camera, String names, String where, String look, int[] box, long first, long last, int seen, int epoch) {
        String name() { return names.split("\\|", 2)[0]; }
    }

    /** Asks the vision model about a picture (base64 JPEG); its answer's text. */
    interface Eyes { String see(String jpeg) throws IOException, InterruptedException; }

    private final CameraTool cameras;
    private final Embedder embedder;
    private final Db db;
    private final Eyes eyes;
    private final long every;
    private final LongSupplier clock;
    private final ZoneId zone;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Long> tried = new ConcurrentHashMap<>();   // camera -> last attempt
    private volatile long spoke;
    private LidarMap lidar;                                          // null: none (tests)
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "room-memory");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public RoomMemory(CameraTool cameras, Embedder embedder,
                      @Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                      @Value("${mcp.rooms.vision-url:}") String url, @Value("${mcp.rooms.vision-model:}") String model,
                      @Value("${mcp.rooms.every-minutes:30}") long minutes) {
        this(cameras, embedder, Db.at(dataDir), url == null || url.isBlank() ? null : over(url.strip().replaceAll("/+$", ""), model),
                Duration.ofMinutes(Math.max(5, minutes)).toMillis(), System::currentTimeMillis, ZoneId.systemDefault());
    }

    RoomMemory(CameraTool cameras, Embedder embedder, Db db, Eyes eyes, long every, LongSupplier clock, ZoneId zone) {
        this.cameras = cameras;
        this.embedder = embedder;
        this.db = db;
        this.eyes = eyes;
        this.every = every;
        this.clock = clock;
        this.zone = zone;
    }

    @Autowired(required = false)
    void lidar(LidarMap lidar) { this.lidar = lidar; }

    private List<LidarMap.Place> places() {
        try {
            return lidar == null ? List.of() : lidar.places();
        } catch (Exception e) {
            log.warn("Room maps: {}", e.toString());
            return List.of();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (eyes != null) timer.scheduleWithFixedDelay(this::tick, 120, 60, TimeUnit.SECONDS);
    }

    /** Someone is talking with a Facet: the model is theirs for now. */
    public void talking() { spoke = clock.getAsLong(); }

    // ---- looking ---------------------------------------------------------------------------------

    /**
     * Every minute: one look, by the camera waiting longest, if one is due and nobody is talking. With
     * peers (Sync) the memory is shared, and the server a camera was switched on at does its looking
     * while it's online.
     */
    void tick() {
        try {
            long now = clock.getAsLong();
            // what a peer sent for a camera that was switched off here meanwhile
            run("DELETE FROM room_things WHERE last < ? AND camera NOT IN (SELECT camera FROM room_cams)", now - Duration.ofDays(1).toMillis());
            if (now - spoke < QUIET) return;
            Sync sync = Sync.current();
            Optional<Cam> due = cams().stream()
                    .filter(c -> now - c.at() >= every && now - tried.getOrDefault(key(c.camera()), 0L) >= Math.min(every, Duration.ofMinutes(10).toMillis())
                            && (sync == null || !sync.othersLook(c.camera())))
                    .min(Comparator.comparingLong(Cam::at));
            if (due.isPresent()) lookNow(due.get().camera());
        } catch (Exception e) {
            log.warn("Room memory: {}", e.toString());
        }
    }

    private static String key(String camera) { return camera.toLowerCase(Locale.ROOT); }

    /** One look through a switched-on camera, kept. Says how it went. */
    public synchronized String lookNow(String camera) {
        Cam cam = cam(camera).orElse(null);
        if (cam == null) return "\"" + camera + "\" isn't switched on.";
        if (eyes == null) return "No vision model is set (mcp.rooms.vision-url).";
        long now = clock.getAsLong();
        tried.put(key(cam.camera()), now);
        CameraTool.Camera c = cameras.all().stream().filter(x -> x.name().equalsIgnoreCase(cam.camera())).findFirst().orElse(null);
        if (c == null) return note(cam, "The camera isn't on the network.");
        String jpeg;
        try {
            jpeg = cameras.snapshot(c);
            if (brightness(jpeg) < DARK) return note(cam, "Too dark to see.");
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return note(cam, "The camera didn't answer.");
        }
        Look look;
        try {
            look = parse(eyes.see(jpeg));
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.info("Room memory: no description from the vision model for {}: {}", c.name(), e.toString());
            return note(cam, "The vision model didn't answer.");
        }
        if (!look.usable()) return note(cam, "Couldn't make out the room.");
        if (cam(camera).isEmpty()) return "Switched off meanwhile.";      // nothing kept
        keep(cam, c.room(), look, now);
        return "Looked: " + look.things().size() + " things.";
    }

    private String note(Cam cam, String why) {
        run("UPDATE room_cams SET note = ? WHERE camera = ?", why, cam.camera());
        return why;
    }

    static double brightness(String jpeg) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(jpeg)));
        if (img == null) throw new IOException("not a picture");
        long sum = 0, n = 0;
        for (int y = 0; y < img.getHeight(); y += 8) for (int x = 0; x < img.getWidth(); x += 8) {
            int p = img.getRGB(x, y);
            sum += ((p >> 16 & 255) * 3 + (p >> 8 & 255) * 6 + (p & 255)) / 10;
            n++;
        }
        return (double) sum / n;
    }

    private static final Pattern PEOPLE = Pattern.compile("\\b(person|people|man|men|woman|women|boy|girl|child|children|baby|someone|somebody|face|faces|human)\\b",
            Pattern.CASE_INSENSITIVE);

    /** The model's JSON, fenced or not. People are dropped here too, in case it mentions them anyway. */
    Look parse(String answer) throws IOException {
        int a = answer == null ? -1 : answer.indexOf('{'), b = answer == null ? -1 : answer.lastIndexOf('}');
        if (a < 0 || b <= a) throw new IOException("no JSON in the answer");
        JsonNode n = json.readTree(answer.substring(a, b + 1));
        List<Thing> things = new ArrayList<>();
        for (JsonNode o : n.path("objects")) {
            String name = clean(o.path("name").asText(""), 40);
            JsonNode bx = o.path("box");
            if (name.isEmpty() || PEOPLE.matcher(name).find() || bx.size() != 4 || things.size() >= MAX_THINGS) continue;
            int[] box = new int[4];
            for (int i = 0; i < 4; i++) box[i] = Math.max(0, Math.min(1000, bx.get(i).asInt()));
            if (box[2] <= box[0] || box[3] <= box[1]) continue;
            String where = clean(o.path("where").asText(""), 160), look = clean(o.path("look").asText(""), 120);
            things.add(new Thing(name, PEOPLE.matcher(where).find() ? "" : where, PEOPLE.matcher(look).find() ? "" : look, box));
        }
        String summary = Arrays.stream(clean(n.path("summary").asText(""), 700).split("(?<=[.!?])\\s+"))
                .filter(s -> !PEOPLE.matcher(s).find()).collect(Collectors.joining(" "));
        return new Look(n.path("usable").asBoolean(true) && !(summary.isBlank() && things.isEmpty()), summary, things);
    }

    private static String clean(String s, int max) {
        String t = s.replace('|', ' ').replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max).trim() : t;
    }

    /** Files a look: each thing with the spot it was in before, or as a new one. */
    void keep(Cam cam, String room, Look look, long now) {
        synchronized (db) {
            List<Spot> spots = spots(cam.camera()).stream().filter(s -> s.epoch() == cam.epoch()).toList();
            long before = cam.at();
            List<Spot> lastLook = spots.stream().filter(s -> s.last() == before).toList();
            Spot[] was = match(look.things(), spots);
            long same = Arrays.stream(was).filter(s -> s != null && s.last() == before).count();
            int epoch = cam.epoch();
            if (lastLook.size() >= 4 && look.things().size() >= 4 && same * 4 <= lastLook.size()) {   // the camera was moved
                epoch++;
                was = new Spot[look.things().size()];
                log.info("Room memory: {} looks somewhere else now", cam.camera());
            }
            try {
                db.conn().setAutoCommit(false);
                try {
                    for (int i = 0; i < was.length; i++) {
                        Thing t = look.things().get(i);
                        String box = Arrays.stream(t.box()).mapToObj(String::valueOf).collect(Collectors.joining(","));
                        if (was[i] == null) {
                            run("INSERT INTO room_things (camera, names, place, look, box, first, last, seen, epoch) VALUES (?,?,?,?,?,?,?,1,?)",
                                    cam.camera(), t.name(), t.where(), t.look(), box, now, now, epoch);
                        } else {
                            Set<String> names = new LinkedHashSet<>(List.of(t.name().toLowerCase(Locale.ROOT)));
                            for (String s : was[i].names().split("\\|")) names.add(s.toLowerCase(Locale.ROOT));
                            run("UPDATE room_things SET names = ?, place = ?, look = ?, box = ?, last = ?, seen = seen + 1 WHERE id = ?",
                                    names.stream().limit(5).collect(Collectors.joining("|")), t.where(), t.look(), box, now, was[i].id());
                        }
                    }
                    run("DELETE FROM room_things WHERE camera = ? AND last < ?", cam.camera(), now - KEEP);
                    run("UPDATE room_cams SET room = ?, at = ?, summary = ?, epoch = ?, note = NULL WHERE camera = ?",
                            room == null ? "" : room, now, look.summary(), epoch, cam.camera());
                    db.conn().commit();
                } catch (RuntimeException | SQLException e) {
                    db.conn().rollback();
                    throw e;
                } finally {
                    db.conn().setAutoCommit(true);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Can't save the look: " + e.getMessage(), e);
            }
        }
    }

    /** For each thing, the known spot it is in (each spot once, the best fits first), or null. */
    static Spot[] match(List<Thing> things, List<Spot> spots) {
        record Fit(int thing, Spot spot, double score) {}
        List<Fit> fits = new ArrayList<>();
        for (int i = 0; i < things.size(); i++) for (Spot s : spots) {
            Thing t = things.get(i);
            double over = overlap(t.box(), s.box());
            boolean named = sameName(t.name(), s.names());
            boolean near = named && Math.hypot(t.box()[0] + t.box()[2] - s.box()[0] - s.box()[2], t.box()[1] + t.box()[3] - s.box()[1] - s.box()[3]) / 2 < 40;
            if (over >= 0.6 || named && over >= 0.25 || near) fits.add(new Fit(i, s, over + (named ? 0.5 : 0)));
        }
        fits.sort(Comparator.comparingDouble(Fit::score).reversed());
        Spot[] out = new Spot[things.size()];
        Set<Long> taken = new HashSet<>();
        for (Fit f : fits) if (out[f.thing()] == null && taken.add(f.spot().id())) out[f.thing()] = f.spot();
        return out;
    }

    /** How much two boxes cover each other: shared area over total area, 0 to 1. */
    static double overlap(int[] a, int[] b) {
        double w = Math.min(a[2], b[2]) - Math.max(a[0], b[0]), h = Math.min(a[3], b[3]) - Math.max(a[1], b[1]);
        if (w <= 0 || h <= 0) return 0;
        double both = w * h;
        return both / ((double) (a[2] - a[0]) * (a[3] - a[1]) + (double) (b[2] - b[0]) * (b[3] - b[1]) - both);
    }

    // ---- words -----------------------------------------------------------------------------------

    private static final Set<String> SKIP = Set.of("the", "a", "an", "my", "our", "your", "his", "her", "their", "of", "some", "any", "that", "this");

    static List<String> words(String s) {
        return Arrays.stream(s.toLowerCase(Locale.ROOT).replaceAll("['’]s\\b", "").split("[^\\p{L}\\p{N}]+")).filter(w -> !w.isEmpty() && !SKIP.contains(w))
                .map(w -> w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") ? w.substring(0, w.length() - 1) : w).toList();
    }

    /** The last word is what a thing is ("coffee mug", "blue mug"). */
    private static String head(String name) {
        List<String> w = words(name);
        return w.isEmpty() ? "" : w.get(w.size() - 1);
    }

    static boolean sameName(String name, String names) {
        String h = head(name);
        return !h.isEmpty() && Arrays.stream(names.split("\\|")).anyMatch(n -> head(n).equals(h));
    }

    /** Asked-for words against a thing: every one is in its names or look, and what it is is in its names. */
    static boolean fits(String asked, Spot s) {
        List<String> want = words(asked), names = words(s.names()), all = new ArrayList<>(names);
        all.addAll(words(s.look()));
        return !want.isEmpty() && names.contains(want.get(want.size() - 1)) && all.containsAll(want);
    }

    String when(long at) {
        long now = clock.getAsLong(), min = (now - at) / 60_000;
        if (min < 2) return "just now";
        if (min < 60) return min + " minutes ago";
        ZonedDateTime t = Instant.ofEpochMilli(at).atZone(zone), today = Instant.ofEpochMilli(now).atZone(zone);
        String clockTime = t.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US));
        if (t.toLocalDate().equals(today.toLocalDate())) return "at " + clockTime;
        if (t.toLocalDate().equals(today.toLocalDate().minusDays(1))) return "yesterday at " + clockTime;
        return "on " + t.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US));
    }

    private static String at(Cam c) {
        return c.room() == null || c.room().isBlank() ? "by the \"" + c.camera() + "\" camera" : "in the " + c.room();
    }

    // ---- the tools -------------------------------------------------------------------------------

    private static final String NOTHING = "No camera is remembering what the rooms look like yet (they're switched on in Integrations). "
            + "Use camera_look to see a room right now.";

    @Tool(name = "describe_room", description = "What a room looks like: what kind of place it is, what's in it and where, "
            + "remembered from the cameras' looks over the day; and where a piFacet's sensors can tell, what goes on there now and what just happened (who sits where, who came in, a door opened). Use it for \"what does the office look like\" or \"what's in "
            + "the office\". To see what is happening right now, or who is there, use camera_look instead.")
    public String describe(@ToolParam(description = "The room, e.g. office. Leave it out for every room known", required = false) String room) {
        List<Cam> all = cams();
        String want = room == null ? "" : FacetNetwork.norm(room);
        String mapped = places().stream().filter(p -> want.isEmpty() || FacetNetwork.norm(p.room()).equals(want)).limit(12)
                .map(p -> LidarMap.say(p, this::when)).collect(Collectors.joining("\n"));
        String looks = looks(room, want, all), now = String.join("\n", lidar == null ? List.<String>of() : lidar.goingOn(want, true));
        return java.util.stream.Stream.of(now, looks == null ? "" : looks, mapped).filter(s -> !s.isEmpty()).collect(Collectors.joining("\n"));
    }

    /** What the cameras remember of it. */
    private String looks(String room, String want, List<Cam> all) {
        if (all.isEmpty()) return NOTHING;
        List<Cam> seen = all.stream().filter(c -> c.at() > 0).sorted(Comparator.comparingLong(Cam::at).reversed()).toList();
        if (seen.isEmpty()) return "The cameras haven't had a look yet. Use camera_look to see a room right now.";
        List<Cam> picked = want.isEmpty() ? seen : seen.stream()
                .filter(c -> FacetNetwork.norm(c.room()).equals(want) || FacetNetwork.norm(c.camera()).equals(want)).toList();
        if (picked.isEmpty()) return "Nothing is remembered about \"" + room + "\". Known: "
                + seen.stream().map(c -> c.room() == null || c.room().isBlank() ? c.camera() : c.room()).distinct().collect(Collectors.joining(", ")) + ".";
        StringBuilder out = new StringBuilder();
        if (picked.size() > 1) out.append("(Each camera sees its own part, often of the same room, so the same thing can come up twice.)\n");
        for (Cam c : picked.stream().limit(4).toList()) {
            List<Spot> now = spots(c.camera()).stream().filter(s -> s.last() == c.at()).toList();
            out.append("Seen ").append(at(c)).append(' ').append(when(c.at())).append(": ").append(c.summary());
            if (!now.isEmpty()) out.append(" There: ").append(now.stream().limit(12)
                    .map(s -> s.name() + (s.where().isEmpty() ? "" : " (" + s.where() + ")")).collect(Collectors.joining("; "))).append('.');
            out.append('\n');
        }
        return out.toString().trim();
    }

    @Tool(name = "find_object", description = "Where something was last seen in the house: a mug, a bag, the drum kit. Remembered from "
            + "the cameras' looks over the day and the lidar's map of the room, with when it was seen and where it was before if it moved, and for a door on that map whether it's open. Use it for \"where did "
            + "I leave my mug\", \"where's my chair\" or \"have you seen my bag\".")
    public String find(@ToolParam(description = "What to look for, in a word or two, e.g. mug or red bag") String object) {
        if (object == null || words(object).isEmpty()) return "Say what to look for.";
        List<Cam> cams = cams();
        List<LidarMap.Place> places = places();
        if (cams.isEmpty() && places.isEmpty()) return NOTHING;
        List<Spot> all = new ArrayList<>(spots(null));
        // things named on a lidar's map are found the same way; camera "" and id -1, -2... say which
        for (int i = 0; i < places.size(); i++) {
            all.add(new Spot(-1 - i, "", places.get(i).name().replace('|', ' '), "", "", new int[4], 0, places.get(i).seen(), 1, 0));
        }
        List<Spot> hits = all.stream().filter(s -> fits(object, s)).toList();
        boolean close = false;
        if (hits.isEmpty()) { hits = alike(object, all); close = !hits.isEmpty(); }
        if (hits.isEmpty()) return "The cameras haven't noticed any \"" + object.trim() + "\". Small things are easy to miss: "
                + "camera_look can check a room right now.";
        List<String> lines = new ArrayList<>();
        // Newest first; two spots of the same thing on one camera are one line when it moved.
        List<Spot> order = hits.stream().sorted(Comparator.comparingLong(Spot::last).reversed()).toList();
        Set<Long> told = new HashSet<>();
        for (Spot s : order) if (s.id() < 0 && lines.size() < 3) lines.add(LidarMap.say(places.get((int) (-1 - s.id())), this::when));   // measured: first
        for (Spot s : order) {
            if (s.id() < 0) continue;
            if (lines.size() >= 4 || told.contains(s.id())) continue;
            Cam c = cams.stream().filter(x -> x.camera().equalsIgnoreCase(s.camera())).findFirst().orElse(null);
            if (c == null) continue;
            boolean there = s.last() == c.at();
            if (!there && !lines.isEmpty()) continue;                   // old spots only matter when it's nowhere now
            String line = "The " + s.name() + ", " + at(c) + ": " + (s.where().isEmpty() ? "in view" : s.where())
                    + (s.look().isEmpty() ? "" : " (" + s.look() + ")") + ", seen " + when(s.last())
                    + (there ? "." : ". The camera hasn't seen it there since.");
            Optional<Spot> from = there ? movedFrom(s, all) : Optional.empty();
            if (from.isPresent()) {
                told.add(from.get().id());
                line += " It has moved: until " + when(from.get().last()).replaceFirst("^(at|on) ", "") + " it was "
                        + (from.get().where().isEmpty() ? "somewhere else in view" : from.get().where()) + ".";
            }
            lines.add(line);
        }
        return (close ? "Closest to \"" + object.trim() + "\":\n" : "") + String.join("\n", lines);
    }

    /** Where this thing was before: a spot of the same name, seen more than once, left before this one was taken up (and stayed). */
    static Optional<Spot> movedFrom(Spot s, List<Spot> all) {
        if (s.seen() < 2) return Optional.empty();
        List<Spot> same = all.stream().filter(o -> o.id() != s.id() && o.camera().equalsIgnoreCase(s.camera()) && o.epoch() == s.epoch()
                && sameName(s.name(), o.names()) && overlap(s.box(), o.box()) < 0.25).toList();   // (a peer may have filed the same spot too)
        if (same.stream().anyMatch(o -> o.last() >= s.first())) return Optional.empty();   // there are two of them
        return same.stream().filter(o -> o.seen() >= 2).max(Comparator.comparingLong(Spot::last));
    }

    /** By meaning, when no name fits: "fridge" is the refrigerator. */
    private List<Spot> alike(String object, List<Spot> all) {
        List<String> names = all.stream().flatMap(s -> Arrays.stream(s.names().split("\\|"))).distinct().limit(200).toList();
        if (embedder == null || names.isEmpty()) return List.of();
        List<String> texts = new ArrayList<>(names);
        texts.add(String.join(" ", words(object)));
        float[][] v = embedder.embed(texts);
        if (v == null) return List.of();
        Set<String> good = new HashSet<>();
        for (int i = 0; i < names.size(); i++) if (Embedder.cosine(v[i], v[names.size()]) >= LIKE) good.add(names.get(i));
        return all.stream().filter(s -> Arrays.stream(s.names().split("\\|")).anyMatch(good::contains)).toList();
    }

    // ---- switches (hub.RoomController) -------------------------------------------------------------

    /** Every camera, and whether it remembers its room: for the Integrations page. */
    public List<Map<String, Object>> list() {
        Map<String, Cam> on = new LinkedHashMap<>();
        for (Cam c : cams()) on.put(key(c.camera()), c);
        List<Map<String, Object>> out = new ArrayList<>();
        for (CameraTool.Camera c : cameras.all()) out.add(row(c.name(), c.room(), on.remove(key(c.name())), true));
        for (Cam c : on.values()) out.add(row(c.camera(), c.room(), c, false));   // switched on, away now
        return out;
    }

    private Map<String, Object> row(String name, String room, Cam c, boolean here) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("camera", name);
        m.put("room", room == null ? "" : room);
        m.put("on", c != null);
        m.put("here", here);
        if (c != null) {
            m.put("at", c.at());
            m.put("summary", c.summary() == null ? "" : c.summary());
            m.put("things", spots(name).stream().filter(s -> s.last() == c.at()).map(Spot::name).toList());
            m.put("note", c.note() == null ? "" : c.note());
        }
        return m;
    }

    /** On: it looks within a minute or so. Off: everything it saw is forgotten. */
    public String set(String camera, boolean on) {
        if (camera == null || camera.isBlank()) return "Which camera?";
        if (!on) {
            synchronized (db) {
                run("DELETE FROM room_things WHERE camera = ?", camera.trim());
                run("DELETE FROM room_cams WHERE camera = ?", camera.trim());
            }
            tried.remove(key(camera.trim()));
            return "\"" + camera.trim() + "\" no longer remembers its room, and what it saw is forgotten.";
        }
        CameraTool.Camera c = cameras.all().stream().filter(x -> x.name().equalsIgnoreCase(camera.trim())).findFirst().orElse(null);
        if (c == null) return "No camera called \"" + camera.trim() + "\" is on now.";
        run("INSERT OR IGNORE INTO room_cams (camera, room) VALUES (?, ?)", c.name(), c.room() == null ? "" : c.room());
        return "\"" + c.name() + "\" now remembers its room.";
    }

    // ---- the database ------------------------------------------------------------------------------

    List<Cam> cams() {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement("SELECT camera, room, at, summary, epoch, note FROM room_cams ORDER BY camera");
                 ResultSet r = p.executeQuery()) {
                List<Cam> out = new ArrayList<>();
                while (r.next()) out.add(new Cam(r.getString(1), r.getString(2), r.getLong(3), r.getString(4) == null ? "" : r.getString(4), r.getInt(5), r.getString(6)));
                return out;
            } catch (SQLException e) {
                throw new IllegalStateException("Can't read the room memory: " + e.getMessage(), e);
            }
        }
    }

    private Optional<Cam> cam(String camera) { return cams().stream().filter(c -> c.camera().equalsIgnoreCase(camera == null ? "" : camera.trim())).findFirst(); }

    /** The spots one camera knows (null: all of them), in the order they were first seen. */
    List<Spot> spots(String camera) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement("SELECT id, camera, names, place, look, box, first, last, seen, epoch FROM room_things"
                    + (camera == null ? "" : " WHERE camera = ?") + " ORDER BY id")) {
                if (camera != null) p.setString(1, camera);
                try (ResultSet r = p.executeQuery()) {
                    List<Spot> out = new ArrayList<>();
                    while (r.next()) out.add(new Spot(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
                            Arrays.stream(r.getString(6).split(",")).mapToInt(Integer::parseInt).toArray(), r.getLong(7), r.getLong(8), r.getInt(9), r.getInt(10)));
                    return out;
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Can't read the room memory: " + e.getMessage(), e);
            }
        }
    }

    private void run(String sql, Object... args) {
        synchronized (db) {
            try (PreparedStatement p = db.conn().prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
                p.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("Can't save to the room memory: " + e.getMessage(), e);
            }
        }
    }

    // ---- the vision model ----------------------------------------------------------------------------

    /** An OpenAI-style chat endpoint with a model that takes pictures (e.g. qwen4). */
    private static Eyes over(String url, String model) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(4)).build();
        ObjectMapper json = new ObjectMapper();
        return jpeg -> {
            String body = json.writeValueAsString(Map.of("model", model, "temperature", 0.1, "max_tokens", 2500,
                    "chat_template_kwargs", Map.of("enable_thinking", false),
                    "messages", List.of(Map.of("role", "user", "content", List.of(Map.of("type", "text", "text", ASK),
                            Map.of("type", "image_url", "image_url", Map.of("url", "data:image/jpeg;base64," + jpeg)))))));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + "/chat/completions")).timeout(Duration.ofSeconds(120))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IOException("the vision model answered " + r.statusCode());
            return json.readTree(r.body()).path("choices").path(0).path("message").path("content").asText("");
        };
    }
}
