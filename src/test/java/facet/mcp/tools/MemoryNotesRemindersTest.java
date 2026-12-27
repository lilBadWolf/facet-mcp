package facet.mcp.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryNotesRemindersTest {

    @TempDir
    Path dir;

    @Test
    void memoryRemembersRecallsAndForgets() {
        MemoryTool m = new MemoryTool(dir.toString());
        assertThat(m.recall(null, null, null)).isEqualTo("Nothing is in long-term memory yet.");
        assertThat(m.remember("The user's sister is named Dana", null)).isEqualTo("Remembered (#1): The user's sister is named Dana");
        m.remember("The user is allergic to peanuts", null);
        m.remember("Victor owes the user a rematch at chess", "Victor");
        assertThat(m.remember("the user's sister is named dana", null)).startsWith("Already remembered (#1)");
        assertThat(m.recall("sisters", null, null)).isEqualTo("#1: The user's sister is named Dana (learned today)");
        assertThat(m.recall("allergies peanut", null, null)).contains("peanuts");
        assertThat(m.recall(null, "Victor", 2)).isEqualTo("#3: Victor owes the user a rematch at chess (just between you and them, learned today)\n#2: The user is allergic to peanuts (learned today)");
        assertThat(m.recall("chess", "house", null)).startsWith("Nothing in memory matches");   // Victor's own fact
        assertThat(m.recall("chess", null, null)).startsWith("Nothing in memory matches");   // nor said to nobody in particular
        assertThat(m.forget(null, "chess")).startsWith("Nothing in memory matches");
        assertThat(m.recall("chess", "victor", null)).contains("rematch");
        assertThat(m.forget(null, "peanuts")).isEqualTo("Forgot #2: The user is allergic to peanuts");
        assertThat(m.forget(9, null)).isEqualTo("There's no fact #9.");
        assertThat(m.recall(null, null, null)).doesNotContain("peanuts");
    }

    @Test
    void notesSaveAppendSearchAndDelete() throws Exception {
        NotesTool n = new NotesTool(dir.toString());
        assertThat(n.list()).isEqualTo("There are no notes yet.");
        assertThat(n.save("Socks, charger, passport", "Packing list", null)).isEqualTo("Saved the note 'Packing list'.");
        assertThat(n.save("Toothbrush", "packing list", null)).isEqualTo("Added to the note 'Packing list'.");
        assertThat(Files.readString(dir.resolve("notes/packing-list.md")))
                .isEqualTo("# Packing list\n\nSocks, charger, passport\nToothbrush\n");
        assertThat(n.save("Call the plumber about the kitchen sink", null, null)).isEqualTo("Saved the note 'Call the plumber about the kitchen'.");
        assertThat(n.read("packing")).contains("Packing list").contains("Toothbrush");
        assertThat(n.search("passport")).contains("- Packing list").contains("Socks, charger, passport");
        assertThat(n.search("plumbers")).contains("Call the plumber");
        assertThat(n.save("Only this", "Packing list", "replace")).isEqualTo("Replaced the note 'Packing list'.");
        assertThat(n.read("Packing list")).doesNotContain("Toothbrush");
        assertThat(n.delete("packing list")).isEqualTo("Deleted the note 'Packing list'.");
        assertThat(n.read("packing list")).startsWith("There's no note called");
    }

    @Test
    void remindersSetListCancelAndClaimOnce() {
        ZoneId ny = ZoneId.of("America/New_York");
        AtomicReference<ZonedDateTime> now = new AtomicReference<>(ZonedDateTime.of(2026, 12, 17, 14, 0, 0, 0, ny));
        ReminderTool r = new ReminderTool(dir.resolve("reminders.json"), ny, now::get);
        assertThat(r.set("take the bread out", "in 20 minutes"))
                .isEqualTo("Reminder #1 set for Thursday Dec 17 at 2:20 PM (in 20 minutes): take the bread out");
        assertThat(r.set("call mom", "tomorrow at 9am")).contains("Friday Dec 18 at 9:00 AM").contains("in 19 hours");
        assertThat(r.set("x", "yesterday-ish")).startsWith("Error:");
        assertThat(r.list()).startsWith("#1: take the bread out");
        assertThat(r.claimDue("facet")).isEmpty();

        now.set(now.get().plusMinutes(21));
        List<Map<String, Object>> due = r.claimDue("facet-desktop");
        assertThat(due).hasSize(1);
        assertThat(due.get(0)).containsEntry("text", "take the bread out").containsEntry("lateSeconds", 60L);
        assertThat(r.claimDue("facet-device")).isEmpty();          // handed out once
        assertThat(r.list()).doesNotContain("bread").contains("call mom");
        assertThat(r.cancel(null, "mom")).isEqualTo("Cancelled reminder #2: call mom");
        assertThat(r.list()).isEqualTo("There are no reminders set.");
    }
}
