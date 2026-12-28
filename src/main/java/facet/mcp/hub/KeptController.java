package facet.mcp.hub;

import facet.mcp.tools.MemoryTool;
import facet.mcp.tools.NotesTool;
import facet.mcp.tools.ReminderTool;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * What the dashboard's tabs show and change that no other page does: every memory, the notes and the
 * reminders. Under /dashboard, so PeopleGuard asks for the admin key. A memory is changed at
 * /memories/{id}, people and voices at /faces and /voices, the rooms at /rooms.
 */
@RestController
public class KeptController {

    private final MemoryTool memory;
    private final NotesTool notes;
    private final ReminderTool reminders;

    public KeptController(MemoryTool memory, NotesTool notes, ReminderTool reminders) {
        this.memory = memory;
        this.notes = notes;
        this.reminders = reminders;
    }

    /** {shared: what everyone knows, own: {character: its diary and what it was told in confidence}} */
    @GetMapping("/dashboard/memories")
    public Map<String, Object> memories() { return Map.of("shared", memory.shared(), "own", memory.own()); }

    /** {"text", "about"}: about may be left out here (a fact about the home, or nobody known). */
    @PostMapping("/dashboard/memories")
    public Map<String, Object> remember(@RequestBody Map<String, Object> body) {
        String text = str(body, "text");
        if (text == null || text.isBlank() || text.length() > 300) return Map.of("ok", false, "said", "One fact, up to 300 characters.");
        String said = memory.remember(text, null, str(body, "about"));
        return Map.of("ok", said.startsWith("Remembered"), "said", said);
    }

    @GetMapping("/dashboard/notes")
    public List<NotesTool.Page> notes() { return notes.pages(); }

    /** {"id" (none: a new note), "title", "text", "seen"} */
    @PostMapping("/dashboard/notes")
    public NotesTool.Saved saveNote(@RequestBody Map<String, Object> body) {
        return notes.put(str(body, "id"), str(body, "title"), str(body, "text"), body.get("seen") instanceof Number n ? n.longValue() : null);
    }

    @DeleteMapping("/dashboard/notes")
    public NotesTool.Saved deleteNote(@RequestParam String id) { return notes.drop(id); }

    @GetMapping("/dashboard/reminders")
    public List<ReminderTool.Reminder> reminders() { return reminders.open(); }

    /** {"text", "when", "where"} for a new one; with "id" and "was" (the words shown), a change to that one. */
    @PostMapping("/dashboard/reminders")
    public Map<String, Object> saveReminder(@RequestBody Map<String, Object> body) {
        String said = body.get("id") instanceof Number id
                ? reminders.change(id.intValue(), str(body, "text"), str(body, "when"), str(body, "where"), str(body, "was"))
                : reminders.set(str(body, "text"), str(body, "when"), str(body, "where"));
        return Map.of("ok", !said.startsWith("Error"), "said", said.replaceFirst("^Error: ", ""));
    }

    @DeleteMapping("/dashboard/reminders/{id}")
    public Map<String, Object> cancelReminder(@PathVariable int id) {
        String said = reminders.cancel(id, null);
        return Map.of("ok", said.startsWith("Cancelled"), "said", said);
    }

    private static String str(Map<String, Object> body, String k) { return body.get(k) instanceof String s ? s : null; }
}
