package facet.mcp.tools;

import facet.mcp.homeassistant.Integrations;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Who comes into and leaves each room, from whatever watches it: the app's always-on camera
 * (POST /presence), and Home Assistant motion sensors picked in the app's Integrations page. Only
 * the Facets in that room hear about it:
 *
 *   arrived  every Facet in the room wakes (not in its quiet hours); one greets. The camera's own
 *            Facet greets for itself when it is one, so the others don't; otherwise one Facet in
 *            the room (an awake one first) is asked to greet, by name when a camera there saw who.
 *            The room keeps one count of who was greeted, so nobody is greeted twice: a Facet reporting
 *            its own camera is answered with whom to greet ("greet", "strangers").
 *   here     still someone there (keeps the room from counting as empty).
 *   empty    when nothing that watches the room says anyone is there, its Facets go to sleep.
 *
 * A board gets it at POST /api/presence; the app and browsers on their waiting request (AppLink).
 * Facets in other rooms only learn where people are (PeopleBoard, in their notes).
 */
@Service
public class RoomWatch {

    private static final Logger log = LoggerFactory.getLogger(RoomWatch.class);
    static final long GREET_GAP = Duration.ofMinutes(20).toMillis();   // the same person isn't greeted again sooner
    static final long SOURCE_KEEP = Duration.ofMinutes(15).toMillis(); // a watcher not heard from this long says nothing
    static final long SENSOR_EMPTY = Duration.ofMinutes(10).toMillis();// a motion sensor off this long: nobody there
    static final long ARRIVE_GAP = Duration.ofMinutes(2).toMillis();   // one arrival per room this often

    /** A room's state: which watchers say someone's there (and when they last did), who was greeted. */
    static final class Room {
        final Map<String, Long> here = new HashMap<>();
        final Map<String, Long> greeted = new HashMap<>();
        long lastArrive;
        boolean occupied;
    }

    private final FacetNetwork net;
    private final AppLink link;
    private final PeopleBoard people;
    private final FaceIndex faces;            // null: nobody recognized (tests)
    private final CameraTool cameras;         // null: no looking (tests)
    private final Integrations integrations;  // null: no Home Assistant sensors
    private final BiConsumer<FacetNetwork.Device, Map<String, Object>> board;   // how a board is told
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, long[]> sensors = new ConcurrentHashMap<>();       // entity -> {on 0/1, last on, empty told 0/1}
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "room-watch");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public RoomWatch(FacetNetwork net, AppLink link, PeopleBoard people, FaceIndex faces, CameraTool cameras, Integrations integrations) {
        this.net = net;
        this.link = link;
        this.people = people;
        this.faces = faces;
        this.cameras = cameras;
        this.integrations = integrations;
        this.board = this::post;
    }

    /** Tests: boards told through `board`, no cameras or sensors. */
    RoomWatch(FacetNetwork net, AppLink link, PeopleBoard people, BiConsumer<FacetNetwork.Device, Map<String, Object>> board) {
        this.net = net;
        this.link = link;
        this.people = people;
        this.faces = null;
        this.cameras = null;
        this.integrations = null;
        this.board = board;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (integrations != null) timer.scheduleWithFixedDelay(this::checkSensors, 5, 3, TimeUnit.SECONDS);
    }

    static String key(String room) { return FacetNetwork.norm(room == null ? "" : room); }

    /**
     * Something that watches a room says what happened. source: the Facet's name (its camera), or
     * "ha:<entity>". room: where (blank: the source Facet's room). Returns who was told.
     */
    public synchronized Map<String, Object> report(String source, String room, String event, List<String> names, int strangers) {
        String src = source == null ? "" : source.trim();
        String rm = room == null || room.isBlank() ? net.byName(src).map(FacetNetwork.Device::room).orElse("") : room.trim();
        if (rm.isEmpty()) return Map.of("told", List.of(), "said", "No room: set this Facet's room (Settings → Identity).");
        Room r = rooms.computeIfAbsent(key(rm), k -> new Room());
        long now = System.currentTimeMillis();
        r.here.values().removeIf(t -> now - t > SOURCE_KEEP);
        List<String> named = names == null ? List.of() : names.stream().filter(n -> n != null && !n.isBlank()).toList();
        for (String n : named) people.seen(n, src, rm);
        List<FacetNetwork.Device> inRoom = net.faces().stream().filter(d -> key(d.room()).equals(key(rm))).toList();
        List<String> told = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        switch (event == null ? "" : event) {
            case "here" -> r.here.put(src, now);
            case "arrived" -> {
                boolean fresh = !r.occupied || now - r.lastArrive > ARRIVE_GAP;
                r.here.put(src, now);
                r.occupied = true;
                // Who to greet: people not greeted in this room lately (the source Facet keeps its own count).
                List<String> greet = named.stream().filter(n -> now - r.greeted.getOrDefault(n.toLowerCase(Locale.ROOT), 0L) > GREET_GAP).toList();
                int newStrangers = strangers > 0 && now - r.greeted.getOrDefault("?", 0L) > GREET_GAP ? strangers : 0;
                // One person, by themselves: only then may the greeter ask who they are.
                boolean alone = named.size() + strangers == 1 && (!named.isEmpty() || !people.anyoneIn(rm));
                boolean sourceFace = inRoom.stream().anyMatch(d -> d.name().equalsIgnoreCase(src));
                if (sourceFace) {                                          // it greets these itself (not twice)
                    out.put("greet", greet);
                    out.put("strangers", newStrangers);
                    out.put("alone", alone);
                }
                if (!fresh && greet.isEmpty() && newStrangers == 0) break;
                r.lastArrive = now;
                boolean sourceIsFace = sourceFace;
                FacetNetwork.Device greeter = sourceIsFace || (greet.isEmpty() && newStrangers == 0) ? null
                        : inRoom.stream().filter(d -> !d.asleep()).findFirst().orElse(inRoom.isEmpty() ? null : inRoom.get(0));
                if (sourceIsFace || greeter != null) {
                    for (String n : greet) r.greeted.put(n.toLowerCase(Locale.ROOT), now);
                    if (newStrangers > 0) r.greeted.put("?", now);
                }
                for (FacetNetwork.Device d : inRoom) {
                    if (d.name().equalsIgnoreCase(src)) continue;          // it saw them itself
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("event", "arrived");
                    e.put("room", rm);
                    e.put("names", greet);
                    e.put("strangers", newStrangers);
                    e.put("alone", alone);
                    e.put("greet", d == greeter);
                    tell(d, e);
                    told.add(d.name());
                }
            }
            case "empty" -> {
                r.here.remove(src);
                if (!r.here.isEmpty() || !r.occupied) break;              // something else still sees someone
                r.occupied = false;
                for (FacetNetwork.Device d : inRoom) {
                    if (d.name().equalsIgnoreCase(src)) continue;          // it handles itself
                    tell(d, Map.of("event", "empty", "room", rm));
                    told.add(d.name());
                }
            }
            default -> { return Map.of("told", List.of(), "said", "event is arrived, here or empty"); }
        }
        if (!told.isEmpty()) log.info("Room {}: {} from {} → {}", rm, event, src, told);
        out.put("told", told);
        return out;
    }

    private void tell(FacetNetwork.Device d, Map<String, Object> event) {
        if (d.pull()) link.presence(d.name(), event);
        else timer.execute(() -> board.accept(d, event));
    }

    private void post(FacetNetwork.Device d, Map<String, Object> event) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(d.base() + "/api/presence")).timeout(Duration.ofSeconds(4))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(event))).build();
            HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
            // A board takes one a second: the movement's arrival and, a moment later, the same arrival
            // with who it is come closer than that, and the second is the one that names them.
            if (r.statusCode() == 429) {
                Thread.sleep(1100);
                r = http.send(req, HttpResponse.BodyHandlers.ofString());
            }
            if (r.statusCode() != 200 && r.statusCode() != 404) log.info("{} answered {} to a presence event", d.name(), r.statusCode());
        } catch (Exception e) {
            log.info("Couldn't tell {} about its room: {}", d.name(), e.getMessage());
        }
    }

    // ---- Home Assistant motion sensors -----------------------------------------------------------

    void checkSensors() {
        try {
            long now = System.currentTimeMillis();
            for (Integrations.Sensor s : integrations.haSensors()) {
                String state = integrations.haState(s.entity());
                if (state.isEmpty() || state.equals("unavailable") || state.equals("unknown")) continue;
                boolean on = state.equals("on");
                long[] st = sensors.computeIfAbsent(s.entity(), k -> new long[]{on ? 1 : 0, on ? now : 0, 0});
                String src = "ha:" + s.entity();
                if (on) {
                    if (st[0] == 0) arrivedBySensor(src, s.room());         // movement just started
                    else if (now - st[1] > 60_000) report(src, s.room(), "here", List.of(), 0);
                    if (st[0] == 0 || now - st[1] > 60_000) st[1] = now;
                    st[0] = 1;
                    st[2] = 0;
                } else {
                    if (st[0] == 1) st[1] = now;                            // just stopped: the quiet starts now
                    st[0] = 0;
                    if (st[2] == 0 && st[1] > 0 && now - st[1] > SENSOR_EMPTY) { st[2] = 1; report(src, s.room(), "empty", List.of(), 0); }
                }
            }
        } catch (Exception e) {
            log.debug("Sensor check: {}", e.getMessage());
        }
    }

    /**
     * A camera that notices movement itself (an EyeBot) says what happened: on "arrived", look
     * through that same camera first to learn who it is, then report as usual.
     */
    public Map<String, Object> reportLooking(String src, String room, String event) {
        if (!"arrived".equals(event)) return report(src, room, event, List.of(), 0);
        List<String> names = new ArrayList<>();
        int strangers = 0;
        if (cameras != null && faces != null && faces.ready()) {
            CameraTool.Camera c = cameras.find(src).filter(x -> x.name().equalsIgnoreCase(src)).orElse(null);
            if (c != null) {
                try {
                    for (FaceIndex.Seen s : faces.identify(Base64.getDecoder().decode(cameras.snapshot(c)), c.name())) {
                        if (s.name() != null) names.add(s.name()); else strangers++;
                    }
                } catch (Exception e) {
                    log.debug("Looking through {}: {}", c.name(), e.getMessage());
                }
            }
        }
        return report(src, room, "arrived", names, strangers);
    }

    /**
     * A sensor on the network (a SenseBot's radar) says what happened: like a Home Assistant motion
     * sensor, an arrival looks through a camera in that room first, to greet by name.
     */
    public Map<String, Object> reportSensor(String src, String room, String event) {
        if ("arrived".equals(event)) return arrivedBySensor(src, room);
        return report(src, room, event, List.of(), 0);
    }

    /** Movement on a sensor: look through a camera in that room (to greet by name), then report. */
    private Map<String, Object> arrivedBySensor(String src, String room) {
        List<String> names = new ArrayList<>();
        int strangers = lookIn(room, names);
        return report(src, room, "arrived", names, strangers);
    }

    /** Who that camera sees: names into `names`, returns the strangers (0 when it can't look). */
    private int lookThrough(String camera, List<String> names) {
        if (cameras == null || faces == null || !faces.ready()) return 0;
        CameraTool.Camera c = cameras.find(camera).filter(x -> x.name().equalsIgnoreCase(camera)).orElse(null);
        if (c == null) return 0;
        int strangers = 0;
        try {
            for (FaceIndex.Seen s : faces.identify(Base64.getDecoder().decode(cameras.snapshot(c)), c.name())) {
                if (s.name() != null) names.add(s.name()); else strangers++;
            }
        } catch (Exception e) {
            log.debug("Looking through {}: {}", c.name(), e.getMessage());
        }
        return strangers;
    }

    /** Who a camera in that room sees (not the app's own): names into `names`, returns the strangers. */
    private int lookIn(String room, List<String> names) {
        int strangers = 0;
        if (cameras == null || faces == null || !faces.ready()) return 0;
        for (CameraTool.Camera c : cameras.all()) {
            if (!key(c.room()).equals(key(room)) || c.url().startsWith(CameraTool.APP)) continue;   // the app watches itself
            try {
                List<FaceIndex.Seen> seen = faces.identify(Base64.getDecoder().decode(cameras.snapshot(c)), c.name());
                for (FaceIndex.Seen s : seen) { if (s.name() != null) names.add(s.name()); else strangers++; }
                if (!seen.isEmpty()) break;
            } catch (Exception e) {
                log.debug("Looking through {}: {}", c.name(), e.getMessage());
            }
        }
        return strangers;
    }

    /**
     * A sensor that belongs to one Facet (a SenseBot set to it) tells only that Facet: arrived wakes
     * it (greeting by name when a camera in the room sees who), empty lets it sleep. The room's other
     * Facets and its occupancy aren't touched. room: where the sensor is (blank: the Facet's room).
     */
    public synchronized Map<String, Object> reportFor(String src, String room, String event, String facet) {
        return reportFor(src, room, event, facet, false);
    }

    /**
     * The same, following who belongs to whom: `owner` is a Facet, or a camera that belongs to one
     * (a SenseBot in an EyeBot's enclosure: the EyeBot's "facet" says which Facet). An arrival looks
     * through that camera; or through the source itself when it's a camera (`look`, an EyeBot's own
     * motion); otherwise through any camera in the room.
     */
    public synchronized Map<String, Object> reportFor(String src, String room, String event, String owner, boolean look) {
        String target = owner.trim(), camera = look ? src : null;
        FacetNetwork.Device d = null;
        for (int hop = 0; hop < 3 && d == null; hop++) {              // Facet, or camera -> its Facet
            String t = target;
            d = net.faces().stream().filter(x -> x.name().equalsIgnoreCase(t)).findFirst().orElse(null);
            if (d != null) break;
            String next = net.ownerOf(t);
            if (next.isBlank()) break;
            if (camera == null) camera = t;
            target = next.trim();
        }
        if (d == null) return Map.of("told", List.of(), "said", "No Facet called \"" + target + "\" is on right now.");
        String rm = room == null || room.isBlank() ? d.room() : room.trim();
        Map<String, Object> e = new LinkedHashMap<>();
        switch (event == null ? "" : event) {
            case "arrived" -> {
                List<String> seen = new ArrayList<>();
                int strangers = camera != null ? lookThrough(camera, seen) : lookIn(rm, seen);
                Room r = rooms.computeIfAbsent(key(rm), k -> new Room());
                long now = System.currentTimeMillis();
                for (String n : seen) people.seen(n, src, rm);
                List<String> greet = seen.stream().filter(n -> now - r.greeted.getOrDefault(n.toLowerCase(Locale.ROOT), 0L) > GREET_GAP).toList();
                int newStrangers = strangers > 0 && now - r.greeted.getOrDefault("?", 0L) > GREET_GAP ? strangers : 0;
                for (String n : greet) r.greeted.put(n.toLowerCase(Locale.ROOT), now);
                if (newStrangers > 0) r.greeted.put("?", now);
                e.put("event", "arrived");
                e.put("room", rm);
                e.put("names", greet);
                e.put("strangers", newStrangers);
                e.put("alone", seen.size() + strangers == 1 && (!seen.isEmpty() || !people.anyoneIn(rm)));
                e.put("greet", !greet.isEmpty() || newStrangers > 0);
            }
            case "empty" -> { e.put("event", "empty"); e.put("room", rm); }
            case "here" -> { return Map.of("told", List.of()); }       // nothing to tell: it's still awake
            default -> { return Map.of("told", List.of(), "said", "event is arrived, here or empty"); }
        }
        tell(d, e);
        log.info("{} → {} only: {}", src, d.name(), event);
        return Map.of("told", List.of(d.name()));
    }
}
