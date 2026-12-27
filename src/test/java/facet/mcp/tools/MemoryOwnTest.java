package facet.mcp.tools;

import facet.mcp.hub.Db;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** A character's own memories: its diary, what it was told in confidence, and facts that change. */
class MemoryOwnTest {

    @TempDir
    Path dir;

    private void sql(String sql) throws Exception {
        Db db = Db.at(dir);
        synchronized (db) { try (var s = db.conn().createStatement()) { s.executeUpdate(sql); } }
    }

    @Test
    void theDiaryIsOnlyItsOwn() {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("The user likes tea.", null);
        assertThat(m.moment("House", "Sam and I argued about chess, and I lost.", "Sam", "Office", true)).startsWith("Noted (#2)");
        assertThat(m.recall("tea", "house", 5)).isEqualTo("#1: The user likes tea. (learned today)\n"
                + "#2 (your own memory, today, in the Office): Sam and I argued about chess, and I lost.");
        assertThat(m.recall("chess", "ada", 5)).startsWith("Nothing");
        assertThat(m.recall("chess", null, 5)).startsWith("Nothing");
        assertThat(m.own().get("house")).hasSize(1);
        assertThat(m.about("Sam")).hasSize(1);
        assertThat(m.moment("house", "sam and I argued about chess, and I lost.", null, null, null)).startsWith("Already in the diary (#2)");
        assertThat(m.moment("ada", "Sam and I argued about chess, and I lost.", null, null, null)).startsWith("Noted");
        assertThat(m.moment("", "x", null, null, null)).startsWith("Error");
    }

    @Test
    void editedOnThePeoplePage() throws Exception {
        MemoryTool m = new MemoryTool(dir.toString(), new MemoryMeaningTest.Topics());
        m.remember("The user's dog is called Biscuit.", null, "Sam");
        m.moment("house", "Sam lost at chess.", "Sam", "Office", false);
        assertThat(m.edit(1, " The user's dog is called Rex. ", null, "The user's dog is called Biscuit.")).isEqualTo("Saved.");
        assertThat(m.recall("walk", null, 5)).contains("Rex").contains("about Sam").doesNotContain("Biscuit");
        assertThat(m.edit(1, "Something else.", null, "The user's dog is called Biscuit.")).startsWith("Error");   // an old page
        assertThat(m.edit(1, null, true, null)).startsWith("Error");                 // a fact doesn't fade
        assertThat(m.edit(9, "x", null, null)).startsWith("Error");
        assertThat(m.edit(2, " ", null, null)).startsWith("Error");
        assertThat(m.edit(2, "x".repeat(301), null, null)).startsWith("Error");
        assertThat(m.edit(2, null, true, null)).isEqualTo("Saved.");
        sql("UPDATE memories SET created = '2026-01-02' WHERE id = 2");
        MemoryTool later = new MemoryTool(dir.toString());
        assertThat(later.own().get("house")).singleElement().satisfies(x -> {
            assertThat(x.text()).isEqualTo("Sam lost at chess.");
            assertThat(x.kind()).isEqualTo("keep");
            assertThat(x.place()).isEqualTo("Office");
        });
        assertThat(later.edit(2, null, false, null)).isEqualTo("Saved.");
        assertThat(new MemoryTool(dir.toString()).own()).isEmpty();                  // it may fade now, and is old enough to
        sql("UPDATE memories SET kind = 'old' WHERE id = 1");
        assertThat(m.edit(1, "x", null, null)).startsWith("Error");
    }

    @Test
    void onlyADiaryIsStillSomething() {
        MemoryTool m = new MemoryTool(dir.toString());
        m.moment("house", "We talked about whales.", null, null, null);
        assertThat(m.recall("hello", "house", 5)).isEqualTo("#1 (your own memory, today): We talked about whales.");
    }

    @Test
    void aSecretIsForThatCharacterWithThatPersonThere() {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("The user is planning a surprise party.", "house", "Sam");
        assertThat(m.recall("party", "house", 5, "Sam")).contains("just between you and them");
        assertThat(m.recall("party", "house", 5, null)).contains("surprise party");      // nobody known to be here
        assertThat(m.recall("party", "house", 5, "Alex")).startsWith("Nothing");
        assertThat(m.recall("party", "house", 5, "Sam, Alex")).startsWith("Nothing");
        assertThat(m.recall("party", "ada", 5, "Sam")).startsWith("Nothing");
        // Told to another one too: it doesn't let on that it was known.
        assertThat(m.remember("The user is planning a surprise party.", "ada", "Sam")).startsWith("Remembered (#2)");
    }

    @Test
    void askedToKeepWhatWasJustSaid() {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("The user is planning a party.", null);
        assertThat(m.remember("The user is planning a party.", "house")).startsWith("Remembered (#1), only by you now");
        assertThat(m.recall("party", "ada", 5)).startsWith("Nothing");
    }

    @Test
    void whatEveryoneKnewBeforeTodayStaysShared() throws Exception {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("The user is planning a party.", null);
        sql("UPDATE memories SET created = '2026-01-02'");
        assertThat(m.remember("The user is planning a party.", "house")).startsWith("Already remembered (#1)");
        assertThat(m.recall("party", "ada", 5)).contains("party. (learned ");
    }

    @Test
    void aChangedFactReplacesTheOldOne() {
        MemoryTool m = new MemoryTool(dir.toString(), new MemoryMeaningTest.Topics());
        m.remember("The user's dog is called Biscuit.", null, "Sam");
        m.remember("The user plays guitar.", null);
        assertThat(m.remember("The user's dog is called Rex now.", null, null, 1)).contains("(instead of #1");
        assertThat(m.recall("walk", null, 5)).contains("Rex").contains("about Sam").doesNotContain("Biscuit");
        assertThat(m.about("Sam")).hasSize(2);                                       // the page still shows what it was
        // Not the same subject: both stay.
        assertThat(m.remember("The user is allergic to peanuts.", null, null, 2)).doesNotContain("instead");
        assertThat(m.recall("music", null, 5)).contains("guitar");
        // A secret doesn't take away what everyone knows.
        assertThat(m.remember("The user's dog is off for a walk with Dana.", "house", null, 3)).doesNotContain("instead");
    }

    @Test
    void onlyWhatFitsAndTheName() {
        MemoryTool m = new MemoryTool(dir.toString(), new MemoryMeaningTest.Topics());
        m.remember("The user's name is Sam.", null);
        m.remember("The user is allergic to peanuts.", null);
        m.remember("The user plays guitar.", null);
        assertThat(m.recall("music", null, 10)).contains("guitar").contains("name is Sam").doesNotContain("peanuts");
    }

    @Test
    void smallMomentsFade() throws Exception {
        MemoryTool m = new MemoryTool(dir.toString());
        m.moment("house", "A small thing happened.", null, null, false);
        m.moment("house", "A big thing happened.", null, null, true);
        sql("UPDATE memories SET created = '" + LocalDate.now().minusDays(MemoryTool.FADE_DAYS + 1) + "'");
        assertThat(new MemoryTool(dir.toString()).own().get("house")).extracting(MemoryTool.Memory::text).containsExactly("A big thing happened.");
    }

    @Test
    void whenItWas() {
        LocalDate d = LocalDate.of(2026, 12, 26);
        assertThat(MemoryTool.ago("2026-12-26", d)).isEqualTo("today");
        assertThat(MemoryTool.ago("2026-12-25", d)).isEqualTo("yesterday");
        assertThat(MemoryTool.ago("2026-12-21", d)).isEqualTo("5 days ago");
        assertThat(MemoryTool.ago("2026-12-05", d)).isEqualTo("3 weeks ago");
        assertThat(MemoryTool.ago("2026-08-05", d)).isEqualTo("in August 2026");
        assertThat(MemoryTool.ago(null, d)).isEmpty();
    }

    @Test
    void anOlderDatabaseGetsTheNewColumns() throws Exception {
        Path old = dir.resolve("old");
        java.nio.file.Files.createDirectories(old);
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + old.resolve("facet.db")); var s = c.createStatement()) {
            s.execute("CREATE TABLE memories (id INTEGER PRIMARY KEY, text TEXT NOT NULL, persona TEXT, created TEXT, about TEXT)");
            s.execute("INSERT INTO memories VALUES (1, 'The user likes tea.', NULL, '2026-12-01', NULL)");
        }
        MemoryTool m = new MemoryTool(old.toString());
        assertThat(m.recall("tea", "house", 5)).startsWith("#1: The user likes tea.");
        assertThat(m.moment("house", "We had tea.", null, null, null)).startsWith("Noted (#2)");
    }
}
