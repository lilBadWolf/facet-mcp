package facet.mcp.tools;

import facet.mcp.hub.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * The room maps of devices with a lidar ("lidar" in their caps: a piFacet), kept here so every Facet
 * can say where things are, also while that device is off. A device learns its own map and knows its
 * things' names (GET /api/lidar?room); this only reads and keeps the latest, with when each named thing
 * was last there and where it was before. What the device's camera has twice taken a thing for counts as
 * its name until someone gives it one ("guess"). Things without either may be people, so those aren't kept.
 *
 * What the device works out from its sensors together (who sits where, who came in) is told as it is now and
 * never written down.
 *
 * A place is told by what it's near, since directions from the lidar mean nothing to anyone.
 * x and y are mm from the lidar. Each server reads the devices itself, so Sync has nothing to do.
 */
@Service
public class LidarMap {

    private static final Logger log = LoggerFactory.getLogger(LidarMap.class);

    static final String DOC = "room-maps";
    static final double MOVED = 700;                                 // mm: less than this is a nudge
    static final long BLINK = Duration.ofMinutes(10).toMillis();     // out of sight this long, a thing is no landmark
    static final long FRESH = 3_000, SAVE = Duration.ofMinutes(5).toMillis();

    /** A named thing. guess: a camera's name for it, not a person's. state: "open" or "closed" for a door. was, until: where it stood before it moved ("" if it hasn't), and when it was last there. */
    public record Place(String device, String room, String name, String where, boolean here, boolean moving, long seen, String was, long until, boolean doubtful, boolean guess, String state) {}

    private final FacetNetwork net;
    private final Db db;
    private final Function<FacetNetwork.Device, JsonNode> ask;
    private final LongSupplier clock;
    private final ObjectMapper json = new ObjectMapper();
    private final ObjectNode maps;                                   // device name -> its map
    private final java.util.Map<String, JsonNode> going = new java.util.TreeMap<>();   // device name -> what goes on there, in memory only
    private long polled, saved;
    private String kept = "";
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "lidar-map");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public LidarMap(FacetNetwork net, @Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this(net, Db.at(dataDir), over(), System::currentTimeMillis);
    }

    LidarMap(FacetNetwork net, Db db, Function<FacetNetwork.Device, JsonNode> ask, LongSupplier clock) {
        this.net = net;
        this.db = db;
        this.ask = ask;
        this.clock = clock;
        ObjectNode was = null;
        try {
            String doc = db.doc(DOC);
            if (doc != null && json.readTree(doc) instanceof ObjectNode o) was = o;
        } catch (Exception e) {
            log.warn("Couldn't read the room maps: {}", e.toString());
        }
        maps = was == null ? json.createObjectNode() : was;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        timer.scheduleWithFixedDelay(() -> {
            try { refresh(); } catch (Exception e) { log.warn("Room maps: {}", e.toString()); }
        }, 20, 30, TimeUnit.SECONDS);
    }

    /** Reads every lidar there is, unless that was just done. */
    synchronized void refresh() {
        long now = clock.getAsLong();
        if (now - polled < FRESH) return;
        going.clear();
        for (FacetNetwork.Device d : net.devices()) {
            if (d.pull() || !d.caps().contains("lidar")) continue;
            JsonNode n = ask.apply(d);
            if (n != null && n.path("ok").asBoolean() && n.path("room").path("things").isArray()) {
                keep(d, n.path("room"), now);
                going.put(d.name(), n.path("room"));
            }
        }
        polled = clock.getAsLong();
        String things = maps.toString().replaceAll("\"(seen|at|until|seconds|x|y|w)\":-?[\\d.]+", "");
        if (things.equals(kept) && now - saved < SAVE) return;
        db.putDoc(DOC, maps.toString());
        kept = things;
        saved = now;
    }

    private void keep(FacetNetwork.Device d, JsonNode room, long now) {
        JsonNode before = maps.path(d.name()).path("things");
        ObjectNode map = maps.putObject(d.name());
        map.put("room", d.room() == null ? "" : d.room()).put("at", now).put("moved", room.path("moved").asBoolean()).put("seconds", room.path("seconds").asLong());
        map.set("mm", room.path("mm"));
        map.set("walls", room.path("walls"));
        ArrayNode things = map.putArray("things");
        for (JsonNode t : room.path("things")) {
            boolean guess = t.path("name").asText("").isBlank();
            if (guess && (t.path("guess").asText("").isBlank() || t.path("votes").asInt() < 2 || t.path("part").asInt() != 0 || "wall".equals(t.path("kind").asText()))) continue;
            ObjectNode o = things.addObject();
            o.set("name", t.path(guess ? "guess" : "name"));
            if (guess) o.put("guess", true);
            if (!t.path("state").asText("").isBlank()) o.set("state", t.path("state"));
            for (String k : List.of("id", "x", "y", "w", "here", "moving")) o.set(k, t.path(k));
            long seen = 0;
            for (JsonNode b : before) if (b.path("id").equals(t.path("id"))) seen = b.path("seen").asLong();
            o.put("seen", t.path("here").asBoolean() ? now : seen);
        }
        for (JsonNode t : things) {
            ObjectNode o = (ObjectNode) t;
            JsonNode old = null;
            for (JsonNode b : before) if (b.path("id").equals(t.path("id"))) old = b;
            boolean here = t.path("here").asBoolean();
            // where it stands: taken up once it's still, and kept until it's still somewhere else
            boolean settled = here && !t.path("moving").asBoolean();
            if (old == null || !old.has("stood")) {
                if (settled) stands(o, where(map, t, d.name()), now);
                continue;
            }
            for (String k : List.of("was", "until")) if (old.has(k)) o.set(k, old.get(k));
            JsonNode s = old.path("stood");
            if (!settled) {
                o.set("stood", s);
            } else if (Math.hypot(t.path("x").asDouble() - s.path("x").asDouble(), t.path("y").asDouble() - s.path("y").asDouble()) < MOVED) {
                o.set("stood", s);
                ((ObjectNode) s).put("seen", now).put("where", where(map, t, d.name()));
            } else {
                o.put("was", s.path("where").asText()).put("until", s.path("seen").asLong());
                stands(o, where(map, t, d.name()), now);
            }
        }
    }

    private static void stands(ObjectNode o, String where, long now) {
        o.putObject("stood").put("x", o.path("x").asDouble()).put("y", o.path("y").asDouble()).put("seen", now).put("where", where);
    }

    /** By what it's near: another named thing, or a wall; and how far from the device. */
    static String where(JsonNode map, JsonNode t, String device) {
        double x = t.path("x").asDouble(), y = t.path("y").asDouble(), w = t.path("w").asDouble();
        JsonNode near = null;
        double gap = Double.MAX_VALUE;
        for (JsonNode o : map.path("things")) {
            if (o.path("id").equals(t.path("id")) || o.path("seen").asLong() < map.path("at").asLong() - BLINK) continue;
            double g = Math.max(0, Math.hypot(o.path("x").asDouble() - x, o.path("y").asDouble() - y) - (w + o.path("w").asDouble()) / 2);
            if (g < gap) { gap = g; near = o; }
        }
        List<String> parts = new ArrayList<>();
        if (near != null && gap < 2500) {
            String name = near.path("name").asText().replaceFirst("(?i)^(the|my|our|a|an) ", "");
            parts.add(gap < 600 ? "by the " + name : "about " + SensorsTool.feet(gap / 10) + " from the " + name);
        }
        for (JsonNode l : map.path("walls")) {
            if (off(x, y, l.path(0).asDouble(), l.path(1).asDouble(), l.path(2).asDouble(), l.path(3).asDouble()) < 400 + w / 2) { parts.add("near a wall"); break; }
        }
        parts.add("about " + SensorsTool.feet(Math.hypot(x, y) / 10) + " from " + device.replaceFirst("(?i) camera$", ""));
        return String.join(", ", parts);
    }

    /** How far a point is from a piece of wall. */
    private static double off(double x, double y, double x1, double y1, double x2, double y2) {
        double dx = x2 - x1, dy = y2 - y1, len = dx * dx + dy * dy;
        double k = len == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (y - y1) * dy) / len));
        return Math.hypot(x - x1 - k * dx, y - y1 - k * dy);
    }

    /** Every named thing on every map, as it is now (or was last, for a device that's away). */
    public synchronized List<Place> places() {
        refresh();
        List<Place> out = new ArrayList<>();
        maps.fields().forEachRemaining(e -> {
            JsonNode map = e.getValue();
            boolean current = clock.getAsLong() - map.path("at").asLong() < 90_000;
            for (JsonNode t : map.path("things")) {
                long seen = t.path("seen").asLong();
                if (seen == 0) continue;
                boolean here = current && t.path("here").asBoolean();
                out.add(new Place(e.getKey(), map.path("room").asText(), t.path("name").asText(), where(map, t, e.getKey()), here,
                        here && t.path("moving").asBoolean(), seen, t.path("was").asText(""), t.path("until").asLong(), map.path("moved").asBoolean(),
                        t.path("guess").asBoolean(), here ? t.path("state").asText("") : ""));
            }
        });
        out.sort(Comparator.comparingLong(Place::seen).reversed());
        return out;
    }

    /** One place in words. */
    static String say(Place p, LongFunction<String> when) {
        String name = p.name().replaceFirst("(?i)^(the|my|our|a|an) ", "");
        String out = "The " + name + (p.room().isBlank() ? "" : ", in the " + p.room()) + ": " + p.where()
                + (p.state().isBlank() ? "" : ", " + p.state())
                + (p.moving() ? ", being moved right now" : p.here() ? ", there right now" : ", last seen there " + when.apply(p.seen())) + (p.guess() ? " (measured by a lidar; a camera's guess at what it is)." : " (measured by a lidar).");
        if (!p.was().isBlank() && !p.was().equals(p.where()) && p.until() > 0)
            out += " It has moved: until " + when.apply(p.until()).replaceFirst("^(at|on) ", "") + " it was " + p.was() + ".";
        if (p.doubtful()) out += " The lidar itself may have been moved, so this may be wrong.";
        return out;
    }

    /** What goes on in front of the devices with a lidar, a line each: "In the Office: Sam is sitting in the chair, for 5 minutes."
     *  room: only there ("" for all); happened: also what happened in the last hour. */
    public synchronized List<String> goingOn(String room, boolean happened) {
        refresh();
        List<String> out = new ArrayList<>();
        going.forEach((device, r) -> {
            String in = maps.path(device).path("room").asText("");
            if (!room.isEmpty() && !FacetNetwork.norm(in).equals(room)) return;
            String start = in.isBlank() ? "By " + device + ": " : "In the " + in + ": ";
            for (JsonNode n : r.path("now")) {
                String name = n.path("name").asText("");
                out.add(start + (name.isBlank() ? "someone" : name) + " is " + n.path("doing").asText() + " (" + span(n.path("since_s").asLong()) + " so far).");
            }
            if (happened) for (JsonNode e : r.path("lately")) if (e.path("ago_s").asLong() < 3600) out.add(start + e.path("text").asText() + ", " + span(e.path("ago_s").asLong()) + " ago.");
        });
        return out;
    }

    private static String span(long s) {
        long m = s / 60;
        return m < 1 ? "less than a minute" : m == 1 ? "1 minute" : m < 90 ? m + " minutes" : "about " + Math.round(m / 60.0) + " hours";
    }

    /** The maps as kept: for GET /rooms/map. */
    public synchronized JsonNode maps() { refresh(); return maps.deepCopy(); }

    private static Function<FacetNetwork.Device, JsonNode> over() {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(800)).build();
        ObjectMapper json = new ObjectMapper();
        return d -> {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/lidar?room"))
                        .timeout(Duration.ofMillis(1500)).GET().build(), HttpResponse.BodyHandlers.ofString());
                return r.statusCode() == 200 ? json.readTree(r.body()) : null;
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                return null;
            }
        };
    }
}
