package facet.mcp.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MemoryAboutTest {

    @Test
    void factsAboutPeopleComeFirstAndFollowRenames(@TempDir Path dir) {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("The user likes strong coffee.", null);
        m.remember("Loves horses and wants riding lessons.", null, "Robin");
        m.remember("Plays the drums.", null, "Alex");
        m.remember("The house has a red door.", null);
        m.remember("Works the night shift.", null, "the user");          // not a name: about nobody

        String r = m.recall("door", null, 4, "Robin");
        assertTrue(r.startsWith("#2 (about Robin): Loves horses"), r);
        assertTrue(r.contains("red door"), "then the facts closest to what was said: " + r);
        assertEquals(1, m.about("robin").size());
        assertEquals(1, m.counts().get("alex"));
        assertFalse(m.counts().containsKey("the user"));

        m.renamed("Robin", "Robin Lee");
        assertEquals(1, m.about("Robin Lee").size());
        assertTrue(m.about("Robin").isEmpty());
        assertTrue(m.recall(null, null, 10).contains("(about Robin Lee)"));
    }
}
