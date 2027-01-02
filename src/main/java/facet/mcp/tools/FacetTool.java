package facet.mcp.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Facets knowing about each other: who's showing on which Facet, in which room, and passing a
 * message on ("I'll let Viktor tell them"): the other Facet's persona says it in its own words.
 * A board gets it at once (POST /api/relay); the app and browsers collect theirs when they check
 * in (POST /facets/claim). A message for someone who isn't on, or for a Facet that's asleep, is
 * kept (a day at most, saved in facet-messages.json) and passed on as soon as they're on or it
 * wakes: on a check-in, an mDNS announcement, and every 15 seconds while any are waiting. An
 * urgent one goes through to a sleeping Facet and wakes it.
 */
@Service
public class FacetTool {

    private static final Logger log = LoggerFactory.getLogger(FacetTool.class);
    static final Duration KEEP = Duration.ofHours(24);
    static final Duration KEEP_PERSON = Duration.ofDays(7);   // "next time you see Robin…" can be days off
    static final int MAX_HELD = 50;
    /** "Tell everyone": every face that's on. */
    static final Set<String> EVERYONE = Set.of("everyone", "everybody", "all", "all facets", "every facet",
            "the house", "the whole house", "everyone in the house", "all of them");

    /** A message waiting for someone who wasn't on. */
    public record Held(String to, String from, String message, long at, boolean urgent, boolean person) {
        public Held(String to, String from, String message, long at, boolean urgent) { this(to, from, message, at, urgent, false); }
    }

    /** A message for a face that collects them (the app, a browser). */
    public record Note(String from, String message, boolean urgent) {}

    private final FacetNetwork net;
    private final AppLink link;
    private final PeopleBoard people;
    private final FaceIndex faces;            // who's known by face (null: nobody, in tests)
    private final Path store;                 // null: kept in memory only (tests)
    private final List<Held> held = new ArrayList<>();
    private final Map<String, List<Note>> inbox = new ConcurrentHashMap<>();   // by client name, lower case
    private ScheduledExecutorService timer;
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(2000)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public FacetTool(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir, FacetNetwork net,
                     AppLink link, PeopleBoard people, FaceIndex faces) {
        this.net = net;
        this.link = link;
        this.people = people;
        this.faces = faces;
        this.store = dataDir == null ? null : Path.of(dataDir, "facet-messages.json");
        if (store != null) {                     // a document in the database (JsonFile), once a file
            try {
                String text = facet.mcp.hub.JsonFile.text(store);
                if (text != null) held.addAll(json.readValue(text, new TypeReference<List<Held>>() {}));
            } catch (Exception e) { log.warn("Couldn't read the kept messages: {}", e.getMessage()); }
        }
    }

    FacetTool(FacetNetwork net) { this(null, net, new AppLink(), new PeopleBoard(), null); }

    FacetTool(String dataDir, FacetNetwork net) { this(dataDir, net, new AppLink(), new PeopleBoard(), null); }

    FacetTool(String dataDir, FacetNetwork net, AppLink link, PeopleBoard people) { this(dataDir, net, link, people, null); }

    @PostConstruct
    void start() {
        net.onArrive(this::hello);
        people.onSeen(this::hello);   // someone a message waits for was just seen
        timer = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "facet-messages"); t.setDaemon(true); return t; });
        timer.scheduleWithFixedDelay(() -> {
            try { deliverHeld(); } catch (Exception e) { log.warn("Passing on kept messages: {}", e.getMessage()); }
        }, 15, 15, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() { if (timer != null) timer.shutdownNow(); }

    @Tool(name = "facets_list", description = "List the Facets in the house (talking faces like you, and camera "
            + "nodes): the persona each face is showing, the room it's in, and what it can do. Use it when the user "
            + "asks who else is around or where someone is, or before facet_tell.")
    public String list() {
        List<FacetNetwork.Device> all = net.devices().stream().map(net::live).toList();
        if (all.isEmpty()) return "No other Facets are on the network right now.";
        return all.stream().map(FacetTool::describe).collect(Collectors.joining("\n"));
    }

    static String describe(FacetNetwork.Device d) {
        StringBuilder sb = new StringBuilder("- ");
        if (d.face() && !d.personaName().isEmpty()) sb.append(d.personaName()).append(", on the Facet \"").append(d.name()).append('"');
        else sb.append('"').append(d.name()).append("\" (").append(d.kind()).append(')');
        if (!d.room().isEmpty()) sb.append(", in the ").append(d.room());
        if (d.asleep()) sb.append(" (asleep)");
        if (!d.caps().isEmpty()) sb.append(". Can: ").append(String.join(", ", d.caps()));
        if (!d.desc().isEmpty()) sb.append(". ").append(d.desc());
        return sb.toString();
    }

    /** One line about a face for another's prompt: "Viktor, in the Kitchen (asleep)". */
    static String brief(FacetNetwork.Device d) {
        String who = d.personaName().isEmpty() ? "the Facet \"" + d.name() + "\"" : d.personaName();
        return who + (d.room().isEmpty() ? "" : ", in the " + d.room()) + (d.asleep() ? " (asleep)" : "");
    }

    @Tool(name = "facet_tell", description = "Have the persona on another Facet pass a message on to whoever is with "
            + "it, in its own words and voice (for example when you say you'll let Viktor tell them). 'everyone' "
            + "tells every Facet in the house. The message is said out loud right away; if nobody is showing that "
            + "persona, or that Facet is asleep, it is kept and said when they come on or it wakes.")
    public String tell(@ToolParam(description = "Who should pass it on: that persona's name, the room, the Facet's name, a person (the Facet where they are), or everyone") String to,
                       @ToolParam(description = "What to tell them, in a sentence or two") String message,
                       @ToolParam(description = "Your own name, so they know who it's from") String from,
                       @ToolParam(description = "true only for something important that can't wait (someone at the door, "
                               + "a safety problem, or the user says it's urgent): it wakes a sleeping Facet. Leave it out "
                               + "otherwise.", required = false) Boolean urgent) {
        if (message == null || message.isBlank()) return "Say what the message is.";
        if (message.length() > 400) message = message.substring(0, 400);
        if (to == null || to.isBlank()) return "Say who should pass it on.";
        String sender = from == null || from.isBlank() ? "Someone" : from.trim();
        boolean wake = Boolean.TRUE.equals(urgent);
        if (EVERYONE.contains(FacetNetwork.norm(to))) return tellEveryone(sender, message, wake);
        var target = net.findFace(to);
        if (target.isEmpty()) {   // a person the Facets know by face: the Facet where they are
            var place = people.where(to).filter(PeopleBoard.Place::here);
            if (place.isPresent()) {
                var at = net.byName(place.get().facet()).filter(FacetNetwork.Device::face);
                if (at.isPresent()) {
                    String said = send(at.get(), sender, message, wake);
                    return said.startsWith("Done") ? "Done: " + place.get().name() + " is " + (place.get().room().isEmpty() ? "there" : "in the " + place.get().room())
                            + "; " + said.substring(6) : said;
                }
            }
        }
        if (target.isEmpty() && ((faces != null && faces.knows(to)) || people.where(to).isPresent())) {
            // "Next time you see Robin, tell her…": kept until a Facet sees her.
            return hold(new Held(to.trim(), sender, message, System.currentTimeMillis(), wake, true))
                    ? "Kept: it will be passed on the next time a Facet sees " + to.trim() + " (within a week)."
                    : "Too many messages are waiting already, so this one wasn't kept.";
        }
        if (target.isEmpty()) {
            String who = net.faces().stream().map(FacetTool::brief).collect(Collectors.joining("; "));
            boolean kept = hold(new Held(to.trim(), sender, message, System.currentTimeMillis(), wake));
            return "No Facet is showing " + to + " right now." + (who.isEmpty() ? " No other Facets are on." : " On now: " + who + ".")
                    + (kept ? " The message is kept: " + to + " will pass it on as soon as they're on (within a day)."
                            : " Too many messages are waiting already, so this one wasn't kept.");
        }
        FacetNetwork.Device d = target.get();
        if (d.asleep() && !wake) {   // like reminders: kept for when it wakes, not said to an empty room at night
            String who = d.personaName().isEmpty() ? "The Facet \"" + d.name() + "\"" : d.personaName();
            return hold(new Held(to.trim(), sender, message, System.currentTimeMillis(), false))
                    ? who + (d.room().isEmpty() ? "" : " in the " + d.room()) + " is asleep. The message is kept and passed on when it wakes."
                    : who + " is asleep, and too many messages are waiting already, so this one wasn't kept.";
        }
        return send(d, sender, message, wake);
    }

    /** Every face that's on but the sender's own; sleeping ones keep it for waking unless it's urgent. */
    String tellEveryone(String sender, String message, boolean wake) {
        String me = FacetNetwork.norm(sender);
        List<String> told = new ArrayList<>(), kept = new ArrayList<>(), failed = new ArrayList<>();
        for (FacetNetwork.Device d : net.faces()) {
            String p = FacetNetwork.norm(d.personaName()), id = FacetNetwork.norm(d.persona());
            if (!me.isEmpty() && (me.equals(p) || me.equals(id))) continue;   // not back to the one asking
            String who = d.personaName().isEmpty() ? d.name() : d.personaName();
            if (d.asleep() && !wake) {
                if (hold(new Held(d.name(), sender, message, System.currentTimeMillis(), false))) kept.add(who);
                continue;
            }
            if (send(d, sender, message, wake).startsWith("Done")) told.add(who); else failed.add(who);
        }
        if (told.isEmpty() && kept.isEmpty() && failed.isEmpty()) return "No other Facets are on right now.";
        StringBuilder sb = new StringBuilder();
        if (!told.isEmpty()) sb.append("Done: passing it on now: ").append(String.join(", ", told)).append(". ");
        if (!kept.isEmpty()) sb.append("Asleep, kept for when they wake: ").append(String.join(", ", kept)).append(". ");
        if (!failed.isEmpty()) sb.append("Couldn't reach: ").append(String.join(", ", failed)).append('.');
        return sb.toString().trim();
    }

    private String send(FacetNetwork.Device d, String sender, String message, boolean urgent) {
        String who = d.personaName().isEmpty() ? "the Facet \"" + d.name() + "\"" : d.personaName();
        String where = d.room().isEmpty() ? "" : " in the " + d.room();
        if (d.pull()) {   // the app or a browser: collected at its next check-in (every 20 s)
            inbox.computeIfAbsent(d.name().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(new Note(sender, message, urgent));
            link.nudge(d.name());   // it's waiting (GET /facets/wait): it checks in now
            return "Done: " + who + where + " is passing it on now.";
        }
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", sender);
            m.put("message", message);
            if (urgent) m.put("urgent", true);
            String body = json.writeValueAsString(m);
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/relay"))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) return "Done: " + who + where + " is passing it on now.";
            if (r.statusCode() == 429) return who + " is busy passing on another message; try again in a moment.";
            return who + " couldn't take the message (HTTP " + r.statusCode() + ").";
        } catch (Exception e) {
            return "Couldn't reach the Facet \"" + d.name() + "\": " + e.getMessage();
        }
    }

    /**
     * POST /facets/claim: a Facet checking in, every 20 s and when it comes on, wakes or changes
     * persona. The app and browsers say who they are (persona, room, asleep) and so count as faces;
     * a board is known from its mDNS announcement and sends just its name. Answers with the
     * messages waiting for it, and who else is on, for its prompt.
     */
    public Map<String, Object> claim(String client, String persona, String personaName, String room, boolean asleep) {
        return claim(client, persona, personaName, room, asleep, false);
    }

    public Map<String, Object> claim(String client, String persona, String personaName, String room, boolean asleep, boolean camera) {
        String name = client == null || client.isBlank() ? "facet" : client.trim();
        if (name.length() > 60) name = name.substring(0, 60);
        boolean changed = persona != null && net.checkIn(name, persona, personaName, room, asleep, camera);
        if (changed) deliverHeld();   // kept messages for the persona just switched to (into its inbox)
        else hello();
        List<Note> mine = inbox.remove(name.toLowerCase(Locale.ROOT));
        final String self = name;
        List<FacetNetwork.Device> faces = net.faces();
        List<String> others = faces.stream().filter(d -> !d.name().equalsIgnoreCase(self)).map(FacetTool::brief).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messages", mine == null ? List.of() : mine);
        // EyeBots with a speaker and microphones: with one, a Facet offers its persona the eyebot_ tools.
        List<String> eyebots = net.devices().stream().filter(d -> !d.face() && d.caps().contains("speaker"))
                .map(d -> d.name() + (d.room().isEmpty() ? "" : ", in the " + d.room())).toList();
        if (!eyebots.isEmpty()) out.put("eyebots", eyebots);
        out.put("others", others);
        out.put("mates", mates(name, room, faces).stream().map(d -> Map.of("client", d.name(),
                "name", d.personaName().isEmpty() ? d.name() : d.personaName())).toList());   // those it can make small talk with
        out.put("people", people.present(name));   // the people the Facets see elsewhere in the house
        return out;
    }

    /**
     * The other Facets awake in this room that hear about each other's talking: the app and browsers, and
     * boards whose firmware does ("room" in caps). A board doesn't send its room: it's the announced one.
     */
    private static List<FacetNetwork.Device> mates(String client, String room, List<FacetNetwork.Device> faces) {
        String r = FacetNetwork.norm(room != null && !room.isBlank() ? room
                : faces.stream().filter(d -> !d.pull() && d.name().equalsIgnoreCase(client)).map(FacetNetwork.Device::room).findFirst().orElse(""));
        if (r.isEmpty()) return List.of();
        return faces.stream().filter(d -> (d.pull() || d.caps().contains("room")) && !d.asleep() && !d.name().equalsIgnoreCase(client)
                && FacetNetwork.norm(d.room()).equals(r)).toList();
    }

    /** What a Facet may say about its talking; the rest of what it sends is left out. */
    private static final Map<String, Integer> ROOM_TEXT = Map.of("state", 12, "persona", 40, "name", 60, "text", 1500, "asked", 400,
            "to", 60, "chat", 40);

    /**
     * POST /facets/room: this Facet began or stopped listening, thinking or speaking. Passed on at once
     * to the others in its room (they wait their turn, turn their music down, and know what was said),
     * and kept nowhere. state: listening, thinking, speaking or idle. text: what it's saying; asked: what
     * it answers. to, chat, turn, turns: small talk, for the one it's meant for; open: it makes small talk.
     */
    public int room(String client, String room, Map<String, Object> said) {
        if (client == null || client.isBlank()) return 0;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("client", client.strip());
        ROOM_TEXT.forEach((k, max) -> {
            if (said.get(k) instanceof String s && !s.isBlank()) e.put(k, s.length() > max ? s.substring(0, max) : s);
        });
        for (String k : List.of("turn", "turns")) if (said.get(k) instanceof Number n) e.put(k, n.intValue());
        for (String k : List.of("music", "open")) if (Boolean.TRUE.equals(said.get(k))) e.put(k, true);
        var all = net.facesKnown();
        var them = new ArrayList<>(mates(client.strip(), room, all));
        // Small talk also reaches the one it's for in another room, or in none: two that came close to each other.
        if (e.get("to") instanceof String to && them.stream().noneMatch(d -> d.name().equalsIgnoreCase(to)))
            all.stream().filter(d -> (d.pull() || d.caps().contains("room")) && d.name().equalsIgnoreCase(to) && !d.name().equalsIgnoreCase(client.strip()))
                    .findFirst().ifPresent(them::add);
        for (FacetNetwork.Device d : them) if (d.pull()) link.room(d.name(), e); else tellBoard(d, e);
        return them.size();
    }

    private final Map<String, CompletableFuture<Void>> boardTurns = new ConcurrentHashMap<>();   // one at a time each, in order

    /** To a board (POST /api/room), in the background. One that has waited too long is out of date: skipped, unless it's the last word. */
    private void tellBoard(FacetNetwork.Device d, Map<String, Object> e) {
        long at = System.currentTimeMillis();
        boardTurns.compute(d.name(), (k, before) -> (before == null ? CompletableFuture.<Void>completedFuture(null) : before).thenRunAsync(() -> {
            long late = System.currentTimeMillis() - at;
            if (late > ("idle".equals(e.get("state")) ? 15000 : 4000)) return;
            try {
                http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/room")).timeout(Duration.ofSeconds(3))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(e))).build(),
                        HttpResponse.BodyHandlers.discarding());
            } catch (Exception x) {
                log.debug("Couldn't tell {} about its room: {}", d.name(), x.getMessage());
            }
        }));
    }

    /**
     * POST /facets/announce, for Home Assistant and the like: a message for one Facet (to) or every
     * one, from whoever says (the doorbell, the washer); urgent wakes sleeping ones.
     */
    public String announce(String to, String message, String from, boolean urgent) {
        return tell(to == null || to.isBlank() ? "everyone" : to, message, from == null || from.isBlank() ? "The house" : from, urgent);
    }

    /** A Facet came on, woke or changed persona: pass on what's waiting now, not at the next check. */
    public void hello() {
        ScheduledExecutorService t = timer;
        Runnable run = () -> { try { deliverHeld(); } catch (Exception e) { log.warn("Passing on kept messages: {}", e.getMessage()); } };
        if (t != null) t.execute(run); else run.run();
    }

    private synchronized boolean hold(Held h) {
        if (held.size() >= MAX_HELD) return false;
        held.add(h);
        save();
        return true;
    }

    /** Peer sync (hub.Sync): edits the kept messages (as their JSON) under this tool's lock. */
    public synchronized void syncDoc(java.util.function.UnaryOperator<String> edit) {
        try {
            String next = edit.apply(json.writeValueAsString(held));
            List<Held> got = json.readValue(next, new TypeReference<List<Held>>() {});
            held.clear();
            held.addAll(got);
            save();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The kept messages, oldest first (tests, and anyone curious). */
    public synchronized List<Held> held() { return List.copyOf(held); }

    /**
     * Passes on every kept message whose persona is showing now, or whose person a Facet sees now
     * (to the face in that room); drops ones kept too long.
     */
    public void deliverHeld() {
        List<Held> waiting;
        synchronized (this) {
            long now = System.currentTimeMillis();
            boolean dropped = held.removeIf(h -> now - h.at() > (h.person() ? KEEP_PERSON : KEEP).toMillis());
            if (dropped) save();
            if (held.isEmpty()) return;
            waiting = List.copyOf(held);
        }
        Set<String> used = new HashSet<>();   // one message per board per round (it takes one every 3 s)
        for (Held h : waiting) {
            String when = DateTimeFormatter.ofPattern("h:mm a", Locale.US).format(Instant.ofEpochMilli(h.at()).atZone(ZoneId.systemDefault()));
            // Left on a peer tool server that's online and can reach that Facet: that server passes it on.
            var sync = facet.mcp.hub.Sync.current();
            if (sync != null && sync.othersTurn("message", facet.mcp.hub.Sync.messageKey(h.to(), h.from(), h.message(), h.at()),
                    h.person() ? null : h.to())) continue;
            var target = h.person() ? faceWhere(h.to()) : net.findFace(h.to());
            // A person's message wakes the Facet they walked up to: they're right there.
            if (target.isEmpty() || (target.get().asleep() && !h.urgent() && !h.person())) continue;
            if (!target.get().pull() && !used.add(target.get().name())) continue;
            String said = h.person()
                    ? "(For " + h.to() + ", who is with you now: left at " + when + " to tell them the next time they were seen.) " + h.message()
                    : "(Left for you at " + when + ", while you weren't on.) " + h.message();
            String out = send(target.get(), h.from(), said, h.urgent());
            if (out.startsWith("Done")) {
                log.info("Passed on a kept message for {} from {}", h.to(), h.from());
                synchronized (this) { held.remove(h); save(); }
            }
        }
    }

    /** The face that can speak to someone a Facet sees now: that Facet, or a face in the same room (a camera node can't talk). */
    private java.util.Optional<FacetNetwork.Device> faceWhere(String person) {
        var place = people.where(person).filter(PeopleBoard.Place::here);
        if (place.isEmpty()) return java.util.Optional.empty();
        var at = net.byName(place.get().facet()).filter(FacetNetwork.Device::face);
        if (at.isPresent()) return at;
        String room = FacetNetwork.norm(place.get().room());
        return room.isEmpty() ? java.util.Optional.empty()
                : net.faces().stream().filter(d -> FacetNetwork.norm(d.room()).equals(room)).findFirst();
    }

    private synchronized void save() {
        if (store == null) return;
        try {
            facet.mcp.hub.JsonFile.writeText(store, json.writeValueAsString(held));
        } catch (Exception e) {
            log.warn("Couldn't save the kept messages: {}", e.getMessage());
        }
    }
}
