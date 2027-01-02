package facet.mcp.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Which room a Facet that moves around is in (POST /facets/near). Devices that stay put send a short
 * Bluetooth "I'm here" with a number made from their name (Facet's firmware/common/facet_near.h). The
 * one that moves says every few seconds which it hears and how loud, and is told its room.
 *
 * The room whose device is loudest wins, but only once it has clearly been so for a while: a person in
 * between or an open door changes the loudness by several dB. A room someone told it ("you're in the
 * kitchen") stands until what it hears changes: a room without any device can only be known that way.
 */
@Service
public class Near {

    private static final Logger log = LoggerFactory.getLogger(Near.class);

    /** One device heard: its number, and the loudness lost since one metre away, in dB (small: close). */
    public record Heard(long id, double loss) {}

    // Loss, about: 10 at 3 m in the open, 20 across a room, 30 and up through a wall or two.
    static final double HERE = 26;             // to be taken as in that room
    static final double AWAY = 36;             // quieter than this: not that room any more
    static final double BETTER = 6;            // the new room this much louder than the one it's in
    static final long SURE_MS = 8_000;         // for this long
    static final long LOST_MS = 30_000;        // nothing near for this long: it doesn't know
    static final long QUIET_MS = 12_000;       // no report for this long (it was talking, or off): silence, not distance
    static final double MOVED = 10;            // told its room: a change this big since then means it has moved

    private static final class Where {
        String room = "", next = "";
        long nextSince, lastNear, lastReport;
        Map<String, Double> told;              // what it heard when someone told it its room; null: worked out
        boolean set;                           // room is one we gave or were told
    }

    private final FacetNetwork net;
    private final LongSupplier now;
    private final Map<String, Where> places = new ConcurrentHashMap<>();

    @Autowired
    public Near(FacetNetwork net) { this(net, System::currentTimeMillis); }
    Near(FacetNetwork net, LongSupplier now) { this.net = net; this.now = now; }

    /** FNV-1a (32 bits) of the name, trimmed, ASCII lowercase: the number a device sends. */
    static long id(String name) {
        long h = 2166136261L;
        for (byte b : name.strip().getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c >= 'A' && c <= 'Z') c += 32;
            h = ((h ^ c) * 16777619L) & 0xffffffffL;
        }
        return h == 0 ? 1 : h;
    }

    /**
     * What client hears now, and the room it believes it's in. told: someone just said so (or set it).
     * Answers {"room": where it is, "" when it can't tell, "near": [{name, room, loss}], loudest first
     * (a Facet also has face, persona, moves, open: whom it could say hello to),
     * "rooms": every room some device is in, so it knows one when it's named}.
     */
    public Map<String, Object> hears(String client, String room, boolean told, List<Heard> heard) {
        Map<Long, FacetNetwork.Device> known = new HashMap<>();
        for (FacetNetwork.Device d : net.devices()) known.put(id(d.name()), d);
        java.util.TreeSet<String> all = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (FacetNetwork.Device d : known.values()) if (d.room() != null && !d.room().isBlank()) all.add(d.room().strip());
        List<Map<String, Object>> near = new ArrayList<>();
        Map<String, Double> rooms = new HashMap<>();       // normalized -> its loudest device's loss
        Map<String, String> names = new HashMap<>();
        for (Heard h : heard.stream().sorted(java.util.Comparator.comparingDouble(Heard::loss)).toList()) {
            FacetNetwork.Device d = known.get(h.id());
            if (d == null || d.name().equalsIgnoreCase(client)) continue;
            String r = d.room() == null ? "" : d.room().strip(), k = FacetNetwork.norm(r);
            Map<String, Object> e = new java.util.LinkedHashMap<>(Map.of("name", d.name(), "room", r, "loss", Math.round(h.loss())));
            boolean roams = d.face() && !d.pull();         // a board that's a Facet only sends when it moves around
            face(d, known.values()).ifPresent(f -> {       // one to say hello to, when it's close
                e.put("face", f.name());
                e.put("persona", f.personaName().isEmpty() ? f.name() : f.personaName());
                e.put("moves", roams);
                e.put("open", roams || !f.asleep());
            });
            near.add(e);
            if (k.isEmpty() || roams) continue;                     // a device without a room says nothing about where
            rooms.merge(k, h.loss(), Math::min);
            names.putIfAbsent(k, r);
        }
        Where w = places.computeIfAbsent(client.strip().toLowerCase(Locale.ROOT), k -> new Where());
        synchronized (w) {
            String was = w.room;
            decide(w, room == null ? "" : room.strip(), told, rooms, names);
            if (!was.equals(w.room)) log.info("{} is {} now {}", client, w.room.isEmpty() ? "somewhere unknown" : "in the " + w.room, rooms);
            return Map.of("room", w.room, "near", near, "rooms", List.copyOf(all));
        }
    }

    /** The Facet this device is: itself, or the one on the same Pi ("piFacet camera" is piFacet). */
    private static java.util.Optional<FacetNetwork.Device> face(FacetNetwork.Device d, java.util.Collection<FacetNetwork.Device> all) {
        if (d.face()) return java.util.Optional.of(d);
        String n = d.name().toLowerCase(Locale.ROOT);
        return all.stream().filter(f -> f.face() && f.pull() && n.startsWith(f.name().toLowerCase(Locale.ROOT) + " ")).findFirst();
    }

    private void decide(Where w, String believes, boolean told, Map<String, Double> rooms, Map<String, String> names) {
        long t = now.getAsLong();
        if (t - w.lastReport > QUIET_MS) { w.lastNear = t; w.next = ""; }
        w.lastReport = t;
        if (told || !w.set || !FacetNetwork.norm(believes).equals(FacetNetwork.norm(w.room))) {
            // Told, or set on the Devices page meanwhile, or this server has just started: that's where it is.
            w.set = true;
            w.room = believes;
            w.next = "";
            w.lastNear = t;
            w.told = told ? new HashMap<>(rooms) : null;
            return;
        }
        String best = rooms.entrySet().stream().min(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("");
        double loss = best.isEmpty() ? 99 : rooms.get(best);
        String at = FacetNetwork.norm(w.room);
        double atLoss = rooms.getOrDefault(at, 99.0);
        if (w.told != null && best.equals(at) && loss <= HERE) w.told = null;      // that's what it hears too
        if (w.told != null) {
            // Where it was told, this is what it hears. Until that changes, it hasn't moved.
            double then = best.isEmpty() ? 99 : w.told.getOrDefault(best, 60.0);
            if (best.isEmpty() || best.equals(at) || then - loss < MOVED) { w.next = ""; w.lastNear = t; return; }
        }
        if (atLoss <= AWAY) w.lastNear = t;
        boolean other = !best.isEmpty() && !best.equals(at) && loss <= HERE && atLoss - loss >= BETTER;
        if (other) {
            if (!best.equals(w.next)) { w.next = best; w.nextSince = t; }
            if (t - w.nextSince >= SURE_MS) {
                w.room = names.get(best);
                w.next = "";
                w.told = null;
                w.lastNear = t;
            }
            return;
        }
        w.next = "";
        if (!w.room.isEmpty() && w.told == null && t - w.lastNear >= LOST_MS) w.room = "";
    }
}
