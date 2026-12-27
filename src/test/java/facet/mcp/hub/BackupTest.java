package facet.mcp.hub;

import facet.mcp.tools.MemoryTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class BackupTest {

    @Test
    void aBackupHasEverythingAndCanBeUsed(@TempDir Path dir, @TempDir Path other) throws Exception {
        MemoryTool m = new MemoryTool(dir.toString());
        m.remember("Robin loves horses.", null, "Robin");
        Files.writeString(Files.createDirectories(dir.resolve("notes")).resolve("list.md"), "# List\nmilk");
        Backup b = new Backup(dir.toString(), "", 7);
        assertEquals(true, b.now().get("ok"));
        m.remember("Robin plays chess.", null, "Robin");

        Path made = b.files().get(0);
        assertEquals(dir.resolve("backups"), made.getParent());
        try (var all = Files.list(made.getParent())) { assertEquals(1, all.count(), "nothing half-made is left"); }
        if (made.getFileSystem().supportedFileAttributeViews().contains("posix"))
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(made)));
        try (ZipFile z = new ZipFile(made.toFile())) {
            Files.copy(z.getInputStream(z.getEntry("facet.db")), other.resolve("facet.db"));
            assertEquals("# List\nmilk", new String(z.getInputStream(z.getEntry("notes/list.md")).readAllBytes()));
        }
        String back = new MemoryTool(other.toString()).recall(null, null, 10);
        assertTrue(back.contains("horses") && !back.contains("chess"), back);
    }

    @Test
    void madeOnceADayAndTheOldOnesGo(@TempDir Path dir) throws Exception {
        Backup b = new Backup(dir.toString(), "", 2);
        b.whenDue();
        b.whenDue();
        assertEquals(1, b.files().size(), "not due yet");
        Path first = b.files().get(0), at = first.getParent();
        Files.move(first, at.resolve("facet-2020-01-01-000000.zip"));
        Files.copy(at.resolve("facet-2020-01-01-000000.zip"), at.resolve("facet-2020-01-02-000000.zip"));
        Files.writeString(at.resolve("mine.zip"), "someone else's");
        for (Path p : b.files()) Files.setLastModifiedTime(p, FileTime.fromMillis(System.currentTimeMillis() - 25 * 3600_000L));
        b.whenDue();
        assertEquals(2, b.files().size());
        assertFalse(Files.exists(at.resolve("facet-2020-01-01-000000.zip")), "the oldest goes");
        assertTrue(Files.exists(at.resolve("mine.zip")), "only its own are removed");
        assertEquals(2, b.status().get("count"));
    }

    @Test
    void aFolderThatCantBeUsedIsSaid(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("taken"), "");
        Backup b = new Backup(dir.toString(), file.toString(), 7);
        assertEquals(false, b.now().get("ok"));
        assertNotNull(b.status().get("error"));
    }
}
