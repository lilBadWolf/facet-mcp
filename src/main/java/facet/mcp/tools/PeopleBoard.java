package facet.mcp.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Where the people the Facets know by face are: seen by a look (camera_look, the app's webcam)
 * on a Facet or camera in a room; gone when that Facet says they left (the app's presence
 * watch), or when nobody has seen them for STALE. Answers people_where, and each Facet's
 * check-in ("Alex, in the Office since 2:10 PM"). Kept in memory only.
 */
@Service
public class PeopleBoard {

    static final Duration STALE = Duration.ofMinutes(10);
    static final Duration OTHER_CAMERA = Duration.ofMinutes(2);   // what another camera in the room saw counts this long
    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    /** Where someone is (here) or was last seen. facet: the Facet or camera's name. */
    public record Place(String name, String facet, String room, long since, long last, boolean here) {}

    private final Map<String, Place> places = new ConcurrentHashMap<>();
    private final List<Runnable> onSeen = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Run when someone is seen somewhere new (just arrived, or at another Facet). */
    public void onSeen(Runnable r) { onSeen.add(r); }
    private final LongSupplier clock;

    private LidarMap lidar;                                          // null: none (tests)

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void lidar(LidarMap lidar) { this.lidar = lidar; }

    public PeopleBoard() { this(System::currentTimeMillis); }

    PeopleBoard(LongSupplier clock) { this.clock = clock; }

    /** Seen by a look on that Facet or camera, now. */
    public void seen(String name, String facet, String room) {
        if (name == null || name.isBlank()) return;
        boolean fresh;
        synchronized (this) {
            long t = clock.getAsLong();
            String key = name.toLowerCase(Locale.ROOT);
            Place was = current(places.get(key));
            boolean same = was != null && was.here() && was.facet().equalsIgnoreCase(nz(facet));
            places.put(key, new Place(name, nz(facet), nz(room), same ? was.since() : t, t, true));
            fresh = !same;
        }
        if (fresh) for (Runnable r : onSeen) r.run();
    }

    /**
     * A picture just taken there shows these people, and it's what counts: anyone last seen there who
     * isn't in it has left, and so has anyone another camera in that room saw a while ago (unless it
     * shows nobody: that camera may look elsewhere). unsure: the only faces in it can't be placed, so
     * they may be whoever was there.
     */
    public void look(String facet, String room, List<String> names, boolean strangers, boolean unsure) {
        for (String n : names) seen(n, facet, room);
        if (names.isEmpty() && !strangers && unsure) return;
        boolean anyone = strangers || !names.isEmpty();
        String r = FacetNetwork.norm(nz(room));
        synchronized (this) {
            long t = clock.getAsLong();
            places.replaceAll((k, p) -> {
                if (!p.here() || names.stream().anyMatch(n -> n.equalsIgnoreCase(p.name()))) return p;
                boolean same = p.facet().equalsIgnoreCase(nz(facet));
                boolean before = anyone && !r.isEmpty() && FacetNetwork.norm(p.room()).equals(r) && t - p.last() > OTHER_CAMERA.toMillis();
                return same || before ? new Place(p.name(), p.facet(), p.room(), p.since(), p.last(), false) : p;
            });
        }
    }

    /** The same, from the faces found in it. */
    public void look(String facet, String room, List<FaceIndex.Seen> faces) {
        look(facet, room, faces.stream().map(FaceIndex.Seen::name).filter(java.util.Objects::nonNull).toList(),
                faces.stream().anyMatch(s -> s.name() == null && s.score() < FaceIndex.STRANGER_BELOW), !faces.isEmpty());
    }

    /** That Facet says they've gone (nobody in front of it for a few minutes). */
    public synchronized void left(String facet, List<String> names) {
        long t = clock.getAsLong();
        for (String n : names == null ? List.<String>of() : names) {
            Place p = places.get(n.toLowerCase(Locale.ROOT));
            if (p != null && p.facet().equalsIgnoreCase(nz(facet))) places.put(n.toLowerCase(Locale.ROOT), new Place(p.name(), p.facet(), p.room(), p.since(), t, false));
        }
    }

    public Optional<Place> where(String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        return Optional.ofNullable(current(places.get(name.trim().toLowerCase(Locale.ROOT))));
    }

    /** Whether anyone known is in that room now. */
    public boolean anyoneIn(String room) {
        String r = FacetNetwork.norm(nz(room));
        return !r.isEmpty() && places.values().stream().map(this::current).anyMatch(p -> p != null && p.here() && FacetNetwork.norm(p.room()).equals(r));
    }

    /** Someone known here, at that Facet, now. */
    public boolean at(String name, String facet) {
        return where(name).filter(p -> p.here() && p.facet().equalsIgnoreCase(nz(facet))).isPresent();
    }

    /** For a Facet's note: everyone here now but at that Facet ("Alex, in the Office (since 2:10 PM)"). */
    public List<String> present(String exceptFacet) {
        return places.values().stream().map(this::current).filter(p -> p != null && p.here() && !p.facet().equalsIgnoreCase(nz(exceptFacet)))
                .sorted(Comparator.comparing(Place::name))
                .map(p -> p.name() + (p.room().isEmpty() ? ", at the Facet \"" + p.facet() + "\"" : ", in the " + p.room()) + " (since " + time(p.since()) + ")")
                .collect(Collectors.toList());
    }

    public String describe(Place p) {
        String where = p.room().isEmpty() ? "at the Facet \"" + p.facet() + "\"" : "in the " + p.room();
        return p.here() ? p.name() + " is " + where + ", since " + time(p.since()) + "."
                : p.name() + " was last seen " + where + " at " + time(p.last()) + ".";
    }

    @Tool(name = "people_where", description = "Where the people you know by face are in the house: who is in which "
            + "room now, or where someone was last seen; and where a piFacet's sensors can tell, what they're at (sitting in which chair, at the desk). "
            + "Use it when the user asks where someone is, or where they are themselves.")
    public String whereTool(@ToolParam(description = "Their name; leave it out for everyone", required = false) String name) {
        List<String> now = lidar == null ? List.of() : lidar.goingOn("", false);
        if (name != null && !name.isBlank()) now = now.stream().filter(l -> l.toLowerCase(Locale.ROOT).contains(": " + name.trim().toLowerCase(Locale.ROOT) + " is ")).toList();
        String seen = seen(name);
        return now.isEmpty() ? seen : String.join(" ", now) + (seen.startsWith("No Facet has seen") ? "" : " " + seen);
    }

    private String seen(String name) {
        if (name != null && !name.isBlank()) {
            return where(name).map(this::describe).orElse("No Facet has seen " + name.trim() + " lately.");
        }
        List<Place> all = new ArrayList<>(places.values().stream().map(this::current).filter(p -> p != null).toList());
        if (all.isEmpty()) return "No Facet has seen anyone lately.";
        all.sort(Comparator.comparing(Place::name));
        return all.stream().map(this::describe).collect(Collectors.joining(" "));
    }

    /** Seen too long ago to count as here: last seen there. Dropped after a day. */
    private Place current(Place p) {
        if (p == null) return null;
        long age = clock.getAsLong() - p.last();
        if (age > Duration.ofDays(1).toMillis()) return null;
        if (p.here() && age > STALE.toMillis()) return new Place(p.name(), p.facet(), p.room(), p.since(), p.last(), false);
        return p;
    }

    private static String time(long t) { return AT.format(Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())); }

    private static String nz(String s) { return s == null ? "" : s.trim(); }
}
