package facet.mcp.tools;

import facet.mcp.hub.JsonFile;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Reminders that are spoken when due by whichever Facet is running: Facet polls
 * POST /reminders/claim, and each due reminder is handed out once. One set for a place ("where":
 * a room, a persona or a Facet's name) goes only to the Facet there; if no Facet there is on at
 * all, whichever asks gets it after WHERE_GRACE, so it isn't lost.
 */
@Service
public class ReminderTool {

    private static final DateTimeFormatter SAY = DateTimeFormatter.ofPattern("EEEE MMM d 'at' h:mm a", Locale.US);
    private static final Duration KEEP_DELIVERED = Duration.ofDays(7);
    static final Duration WHERE_GRACE = Duration.ofMinutes(2);

    public record Reminder(int id, String text, long due, String created, Long delivered, String deliveredTo, String where) {
        boolean placed() { return where != null && !where.isBlank(); }
    }

    private final Path file;
    private final ZoneId zone;
    private final Supplier<ZonedDateTime> clock;

    @org.springframework.beans.factory.annotation.Autowired
    public ReminderTool(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                        @Value("${mcp.reminders.zone:}") String zone) {
        this(Path.of(dataDir, "reminders.json"), zone == null || zone.isBlank() ? ZoneId.systemDefault() : ZoneId.of(zone), null);
    }

    ReminderTool(Path file, ZoneId zone, Supplier<ZonedDateTime> clock) {
        this.file = file;
        this.zone = zone;
        this.clock = clock != null ? clock : () -> ZonedDateTime.now(zone);
    }

    @Tool(name = "reminder_set", description = "Set a reminder. When it's due, Facet says it out loud wherever it "
            + "is running. 'when' can be a delay ('in 20 minutes', 'in 2 hours'), a time ('6pm', '18:30', "
            + "'tomorrow at 9am', 'friday at noon', 'tonight at 8') or a date and time ('2026-12-24 08:00'). "
            + "'where' says it only on the Facet in that room or showing that persona ('remind me in the kitchen').")
    public synchronized String set(
            @ToolParam(description = "What to remind the user about, e.g. 'take the bread out'") String text,
            @ToolParam(description = "When, e.g. 'in 20 minutes' or 'tomorrow at 9am'") String when,
            @ToolParam(description = "Only when the user names a place or person: the room, persona or Facet to say it on, "
                    + "e.g. 'kitchen', or a person (said on the Facet where they are then)",
                    required = false) String where) {
        if (text == null || text.isBlank()) return "Error: say what the reminder is for";
        ZonedDateTime now = clock.get();
        ZonedDateTime due;
        try {
            due = WhenParser.parse(when, now);
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
        List<Reminder> all = load();
        int id = all.stream().mapToInt(Reminder::id).max().orElse(0) + 1;
        String place = where == null || where.isBlank() ? null : where.strip();
        all.add(new Reminder(id, text.strip(), due.toInstant().toEpochMilli(), now.toInstant().toString(), null, null, place));
        JsonFile.write(file, all);
        return "Reminder #" + id + " set for " + SAY.format(due) + " (" + until(now, due) + ")"
                + (place == null ? "" : ", in the " + place) + ": " + text.strip();
    }

    public String set(String text, String when) { return set(text, when, null); }

    @Tool(name = "reminder_list", description = "List the reminders that haven't gone off yet.")
    public synchronized String list() {
        ZonedDateTime now = clock.get();
        List<Reminder> open = load().stream().filter(r -> r.delivered() == null)
                .sorted(Comparator.comparingLong(Reminder::due)).toList();
        if (open.isEmpty()) return "There are no reminders set.";
        StringBuilder sb = new StringBuilder();
        for (Reminder r : open) {
            ZonedDateTime due = Instant.ofEpochMilli(r.due()).atZone(zone);
            sb.append("#").append(r.id()).append(": ").append(r.text()).append(", ").append(SAY.format(due))
                    .append(" (").append(until(now, due)).append(")")
                    .append(r.placed() ? ", in the " + r.where() : "").append("\n");
        }
        return sb.toString().strip();
    }

    @Tool(name = "reminder_cancel", description = "Cancel a reminder by its number, or by words from it.")
    public synchronized String cancel(
            @ToolParam(description = "The reminder's number", required = false) Integer id,
            @ToolParam(description = "Words from the reminder, if the number isn't known", required = false) String query) {
        List<Reminder> all = load();
        List<Reminder> open = all.stream().filter(r -> r.delivered() == null).toList();
        Reminder hit = null;
        if (id != null) {
            hit = open.stream().filter(r -> r.id() == id).findFirst().orElse(null);
            if (hit == null) return "There's no open reminder #" + id + ".";
        } else if (query != null && !query.isBlank()) {
            Set<String> q = Words.stems(query);
            int best = open.stream().mapToInt(r -> Words.score(q, r.text())).max().orElse(0);
            List<Reminder> top = open.stream().filter(r -> best > 0 && Words.score(q, r.text()) == best).toList();
            if (top.isEmpty()) return "No open reminder matches '" + query.strip() + "'.";
            if (top.size() > 1) {
                StringBuilder sb = new StringBuilder("Several reminders match; say which number:\n");
                for (Reminder r : top) sb.append("#").append(r.id()).append(": ").append(r.text()).append("\n");
                return sb.toString().strip();
            }
            hit = top.get(0);
        } else {
            return "Error: give the reminder's number or words from it";
        }
        all.remove(hit);
        JsonFile.write(file, all);
        return "Cancelled reminder #" + hit.id() + ": " + hit.text();
    }

    /** Due reminders not yet delivered, marked delivered to {@code client}. */
    public List<Map<String, Object>> claimDue(String client) { return claimDue(client, null, w -> false); }

    /** For a Facet known on the network (or null): placed reminders go only to the one there. */
    public List<Map<String, Object>> claimDue(String client, FacetNetwork.Device me) { return claimDue(client, me, w -> false); }

    public List<Map<String, Object>> claimDue(String client, FacetNetwork.Device me, Predicate<String> someoneThere) {
        return claimDue(client, me, someoneThere, w -> false);
    }

    /**
     * Due reminders for this Facet, marked delivered to {@code client}. A placed one is for {@code me}
     * when it's in that room, shows that persona or has that name; else it waits while
     * {@code someoneThere} says a Facet there is on (asleep too: it says it on waking), and after
     * WHERE_GRACE goes to anyone, saying where it was meant for.
     */
    public synchronized List<Map<String, Object>> claimDue(String client, FacetNetwork.Device me, Predicate<String> someoneThere,
                                                           Predicate<String> personHere) {
        ZonedDateTime now = clock.get();
        long t = now.toInstant().toEpochMilli();
        List<Reminder> all = load();
        List<Map<String, Object>> out = new ArrayList<>();
        List<Reminder> next = new ArrayList<>();
        boolean changed = false;
        for (Reminder r : all) {
            boolean mine = !r.placed() || at(me, r.where()) || personHere.test(r.where())
                    || (t - r.due() > WHERE_GRACE.toMillis() && !someoneThere.test(r.where()));
            // Set on a peer tool server that's online and has a Facet for it: that server says it.
            if (r.delivered() == null && r.due() <= t && mine && othersTurn(r)) { next.add(r); continue; }
            if (r.delivered() == null && r.due() <= t && mine) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.id());
                boolean here = at(me, r.where()) || personHere.test(r.where());
                m.put("text", r.placed() && !here ? "(meant for the " + r.where() + ") " + r.text() : r.text());
                m.put("due", Instant.ofEpochMilli(r.due()).toString());
                m.put("lateSeconds", (t - r.due()) / 1000);
                out.add(m);
                next.add(new Reminder(r.id(), r.text(), r.due(), r.created(), t, client, r.where()));
                changed = true;
            } else if (r.delivered() != null && t - r.delivered() > KEEP_DELIVERED.toMillis()) {
                changed = true;   // drop old delivered ones
            } else {
                next.add(r);
            }
        }
        if (changed) JsonFile.write(file, next);
        return out;
    }

    public synchronized List<Map<String, Object>> pending() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Reminder r : load()) {
            if (r.delivered() != null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("text", r.text());
            m.put("due", Instant.ofEpochMilli(r.due()).atZone(zone).toOffsetDateTime().toString());
            out.add(m);
        }
        return out;
    }

    /** The ones to come, soonest first, for the dashboard. */
    public synchronized List<Reminder> open() {
        return load().stream().filter(r -> r.delivered() == null).sorted(Comparator.comparingLong(Reminder::due)).toList();
    }

    /** Changed by hand: when is null to keep the time. was: the words the page showed, so another reminder that has the number by now isn't changed. */
    public synchronized String change(int id, String text, String when, String where, String was) {
        List<Reminder> all = load();
        for (int i = 0; i < all.size(); i++) {
            Reminder r = all.get(i);
            if (r.id() != id || r.delivered() != null || was != null && !was.equals(r.text())) continue;
            if (text == null || text.isBlank()) return "Error: say what the reminder is for";
            long due = r.due();
            if (when != null && !when.isBlank()) {
                try { due = WhenParser.parse(when, clock.get()).toInstant().toEpochMilli(); }
                catch (IllegalArgumentException e) { return "Error: " + e.getMessage(); }
            }
            all.set(i, new Reminder(id, text.strip(), due, r.created(), null, null, where == null || where.isBlank() ? null : where.strip()));
            JsonFile.write(file, all);
            return "Saved.";
        }
        return "Error: that reminder has changed or gone since";
    }

    private static boolean othersTurn(Reminder r) {
        var sync = facet.mcp.hub.Sync.current();
        return sync != null && sync.othersTurn("reminder", String.valueOf(r.id()), r.where());
    }

    /** Whether this Facet is the place: its room, persona or name. */
    static boolean at(FacetNetwork.Device me, String where) {
        if (me == null) return false;
        String w = FacetNetwork.norm(where);
        return !w.isEmpty() && (w.equals(FacetNetwork.norm(me.room())) || w.equals(FacetNetwork.norm(me.personaName()))
                || w.equals(FacetNetwork.norm(me.persona())) || w.equals(FacetNetwork.norm(me.name())));
    }

    /** Peer sync (hub.Sync): edits the reminders' JSON document under this tool's lock. */
    public synchronized void syncDoc(java.util.function.UnaryOperator<String> edit) {
        try {
            JsonFile.writeText(file, edit.apply(JsonFile.text(file)));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** How many are still to come. */
    public synchronized long waiting() { return load().stream().filter(r -> r.delivered() == null).count(); }

    private List<Reminder> load() {
        return JsonFile.read(file, Reminder.class);
    }

    static String until(ZonedDateTime now, ZonedDateTime due) {
        long min = Math.max(0, Math.round(Duration.between(now, due).toSeconds() / 60.0));
        if (min < 1) return "in under a minute";
        if (min < 60) return "in " + min + (min == 1 ? " minute" : " minutes");
        long h = min / 60, m = min % 60;
        if (h < 24) return "in " + h + (h == 1 ? " hour" : " hours") + (m > 0 ? " " + m + " min" : "");
        long d = Math.round(min / 1440.0);
        return "in " + d + (d == 1 ? " day" : " days");
    }
}
