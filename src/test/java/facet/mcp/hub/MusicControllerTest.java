package facet.mcp.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MusicControllerTest {

    @TempDir Path dir;

    /** An ID3v2 tag with these frames, then a little sound. */
    static byte[] mp3(int version, int encoding, String... frames) throws Exception {
        Charset c = encoding == 1 ? StandardCharsets.UTF_16 : encoding == 3 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (int i = 0; i < frames.length; i += 2) {
            byte[] t = frames[i + 1].getBytes(c);
            int n = t.length + 1;
            body.write(frames[i].getBytes(StandardCharsets.ISO_8859_1));
            body.write(version == 4 ? new byte[] {0, 0, (byte) (n >> 7), (byte) (n & 127)} : new byte[] {0, 0, (byte) (n >> 8), (byte) n});
            body.write(new byte[] {0, 0, (byte) encoding});
            body.write(t);
        }
        int n = body.size() + 20;
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(new byte[] {'I', 'D', '3', (byte) version, 0, 0, 0, 0, (byte) (n >> 7), (byte) (n & 127)});
        all.write(body.toByteArray());
        all.write(new byte[20]);
        all.write(new byte[] {(byte) 0xff, (byte) 0xfb, 1, 2, 3});
        return all.toByteArray();
    }

    @SuppressWarnings("unchecked")
    List<MusicController.Song> songs(MusicController c) { return (List<MusicController.Song>) c.list().getBody(); }

    @Test
    void readsTagsInEveryEncoding() throws Exception {
        String long1 = "A".repeat(200);
        for (int v : new int[] {3, 4}) for (int enc : new int[] {0, 1, 3}) {
            Path p = dir.resolve(v + "-" + enc + ".mp3");
            Files.write(p, mp3(v, enc, "TSSE", long1, "TPE1", "Dion", "TIT2", "Café Wanderer"));
            assertArrayEquals(new String[] {"Dion", "Café Wanderer"}, MusicController.id3(p), "version " + v + ", encoding " + enc);
        }
    }

    @Test
    void brokenTagsAreJustUntagged() throws Exception {
        Path p = dir.resolve("x.mp3");
        byte[] good = mp3(3, 0, "TPE1", "Dion", "TIT2", "The Wanderer");
        for (int cut = 0; cut < good.length; cut++) {
            Files.write(p, java.util.Arrays.copyOf(good, cut));
            assertNotNull(MusicController.id3(p));
        }
        byte[] huge = good.clone();
        huge[14] = (byte) 0xff;                 // a frame that says it's bigger than the file
        Files.write(p, huge);
        assertNull(MusicController.id3(p)[1]);
    }

    @Test
    void namesWithoutTags() {
        assertArrayEquals(new String[] {"Marty Robbins", "Big Iron"}, MusicController.fromName("Marty Robbins - Big Iron (Audio).mp3"));
        assertArrayEquals(new String[] {"", "Rocket 69"}, MusicController.fromName("Rocket 69.mp3"));
        assertArrayEquals(new String[] {"A", "B (Live)"}, MusicController.fromName("A - B (Live) [Official Video].mp3"));
    }

    @Test
    void listsAndServesOnlyTheChosenFolders() throws Exception {
        Files.createDirectories(dir.resolve("Fallout"));
        Files.createDirectories(dir.resolve("Private"));
        byte[] song = mp3(3, 1, "TPE1", "Dion", "TIT2", "The Wanderer");
        Files.write(dir.resolve("Fallout/w.mp3"), song);
        Files.write(dir.resolve("Fallout/notes.txt"), song);
        Files.write(dir.resolve("Private/secret.mp3"), song);
        MusicController c = new MusicController(dir.toString(), "Fallout, ../elsewhere");
        List<MusicController.Song> got = songs(c);
        assertEquals(1, got.size());
        assertEquals("Dion", got.get(0).artist());
        assertEquals("Fallout", got.get(0).folder());
        var r = c.file(got.get(0).id());
        assertEquals(200, r.getStatusCode().value());
        assertArrayEquals(song, r.getBody().getContentAsByteArray());
        assertEquals(404, c.file(MusicController.id("Private/secret.mp3")).getStatusCode().value());
        assertEquals(404, c.file("../Private/secret.mp3").getStatusCode().value());
        assertEquals(2, songs(new MusicController(dir.toString(), "")).size(), "no folders named: all of them");
    }

    @Test
    void offWithoutAFolder() {
        MusicController c = new MusicController("", "");
        assertEquals(404, c.list().getStatusCode().value());
        assertEquals(404, c.file("x").getStatusCode().value());
    }
}
