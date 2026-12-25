package facet.mcp.hub;

import facet.mcp.tools.MemoryTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DbTest {

    record Cam(String name, String url) {}

    @Test
    void oldFilesMoveInOnceAndAreKept(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("memory.json"), "[{\"id\":4,\"text\":\"The user likes tea.\",\"persona\":null,\"created\":\"2026-12-01\"}]");
        Files.writeString(dir.resolve("cameras.json"), "[{\"name\":\"Kitchen\",\"url\":\"http://cam/capture\"}]");

        MemoryTool m = new MemoryTool(dir.toString());
        assertTrue(m.recall(null, null, 10).contains("#4: The user likes tea."));
        assertTrue(Files.exists(dir.resolve("memory.json.migrated")), "the old file is kept as a backup");
        assertFalse(Files.exists(dir.resolve("memory.json")));
        assertTrue(m.remember("Robin loves horses.", null, "Robin").startsWith("Remembered (#5)"));

        List<Cam> cams = JsonFile.read(dir.resolve("cameras.json"), Cam.class);
        assertEquals("Kitchen", cams.get(0).name());
        JsonFile.write(dir.resolve("cameras.json"), List.of(new Cam("Porch", "http://porch/capture")));
        assertEquals("Porch", JsonFile.read(dir.resolve("cameras.json"), Cam.class).get(0).name());
        assertTrue(Files.exists(dir.resolve("facet.db")));

        // A new file with the old name later isn't read again: the database has it.
        Files.writeString(dir.resolve("memory.json"), "[{\"id\":9,\"text\":\"Stale.\"}]");
        assertFalse(new MemoryTool(dir.toString()).recall(null, null, 10).contains("Stale"));
    }

    @Test
    void vectorsRoundTrip() {
        float[] v = {0.25f, -1.5f, 3f};
        assertArrayEquals(v, Db.floats(Db.blob(v)));
    }
}
