package facet.mcp.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class MemoryMeaningTest {

    @TempDir
    Path dir;

    /** A toy embedder: one dimension per topic word, so "meaning" is the topics a text mentions. */
    static class Topics implements Embedder {
        static final List<List<String>> TOPICS = List.of(
                List.of("sister", "dana", "sibling"), List.of("peanut", "allergic", "satay", "eat"),
                List.of("dog", "biscuit", "walk"), List.of("guitar", "music"));
        final AtomicInteger calls = new AtomicInteger();
        boolean down;

        @Override
        public float[][] embed(List<String> texts) {
            calls.incrementAndGet();
            if (down) return null;
            float[][] out = new float[texts.size()][];
            for (int i = 0; i < texts.size(); i++) {
                String t = texts.get(i).toLowerCase().replaceAll("^instruct:.*\\n?query: ", "");
                float[] v = new float[TOPICS.size() + 1];
                v[TOPICS.size()] = 0.05f;                                  // never all zero
                for (int k = 0; k < TOPICS.size(); k++) for (String w : TOPICS.get(k)) if (t.contains(w)) v[k] += 1;
                out[i] = v;
            }
            return out;
        }
    }

    @Test
    void findsFactsByMeaningNotWords() {
        Topics e = new Topics();
        MemoryTool m = new MemoryTool(dir.toString(), e);
        m.remember("The user's sister is named Dana.", null);
        m.remember("The user is allergic to peanuts.", null);
        m.remember("The user's dog is called Biscuit.", null);
        // No word in common with the fact, but the same topic:
        assertThat(m.recall("can I eat this satay?", null, 1)).isEqualTo("#2: The user is allergic to peanuts. (learned today)");
        assertThat(m.recall("take him for a walk", null, 1)).isEqualTo("#3: The user's dog is called Biscuit. (learned today)");
        assertThat(m.recall("what should I get my sibling", null, 2)).startsWith("#1: The user's sister is named Dana.");
    }

    @Test
    void sameMeaningIsNotSavedTwice() {
        MemoryTool m = new MemoryTool(dir.toString(), new Topics());
        m.remember("The user's sister is named Dana.", null);
        assertThat(m.remember("The user has a sister, Dana.", null)).isEqualTo("Already remembered (#1): The user's sister is named Dana.");
        assertThat(m.remember("The user plays guitar.", null)).startsWith("Remembered (#2)");
    }

    @Test
    void withoutTheModelItFallsBackToWords() {
        Topics e = new Topics();
        MemoryTool m = new MemoryTool(dir.toString(), e);
        m.remember("The user is allergic to peanuts.", null);
        e.down = true;
        assertThat(m.recall("satay", null, 5)).startsWith("Nothing in memory matches");
        assertThat(m.recall("peanuts", null, 5)).isEqualTo("#1: The user is allergic to peanuts. (learned today)");
        assertThat(m.remember("The user's sister is named Dana.", null)).startsWith("Remembered (#2)");
    }

    @Test
    void vectorsAreMadeOnceAndFollowForgetting() throws Exception {
        Topics e = new Topics();
        MemoryTool m = new MemoryTool(dir.toString(), e);
        m.remember("The user is allergic to peanuts.", null);
        m.remember("The user plays guitar.", null);
        m.recall("music", null, 1);
        int before = e.calls.get();
        m.recall("music", null, 1);
        assertThat(e.calls.get() - before).isEqualTo(1);                  // just the query
        m.forget(1, null);                                                // gone at once, text and all
        assertThat(vectorTexts()).doesNotContain("peanuts");
        m.forget(null, "guitar");
        assertThat(vectorTexts()).doesNotContain("guitar");
    }

    /** The texts the database holds vectors for (memory_vectors). */
    private String vectorTexts() throws Exception {
        var db = facet.mcp.hub.Db.at(dir);
        synchronized (db) {
            StringBuilder sb = new StringBuilder();
            try (var r = db.conn().createStatement().executeQuery("SELECT text FROM memory_vectors")) { while (r.next()) sb.append(r.getString(1)).append("\n"); }
            return sb.toString();
        }
    }

    @Test
    void factsSavedBeforeVectorsExistGetThem() {
        new MemoryTool(dir.toString()).remember("The user is allergic to peanuts.", null);   // words-only server
        MemoryTool m = new MemoryTool(dir.toString(), new Topics());
        assertThat(m.recall("satay", null, 1)).isEqualTo("#1: The user is allergic to peanuts. (learned today)");
    }
}
