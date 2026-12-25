package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Voices by fingerprint, with made-up fingerprints: each "clip" names the voice it sounds like. */
class VoiceIndexTest {

    /** Unit vectors: the same base for one speaker, a little turn for a different take. */
    private static float[] voice(int speaker, double turn) {
        float[] v = new float[8];
        v[speaker] = (float) Math.cos(turn);
        v[(speaker + 1) % 8] = (float) Math.sin(turn);
        return v;
    }

    private final Map<String, VoiceIndex.Print> prints = new HashMap<>();

    private byte[] clip(String key, int speaker, double turn, double speech) {
        prints.put(key, new VoiceIndex.Print(voice(speaker, turn), speech));
        return key.getBytes();
    }

    private VoiceIndex index(Path dir) {
        return new VoiceIndex(dir.toString(), b -> prints.get(new String(b)));
    }

    @Test
    void aNewVoiceIsKeptAndKnownAgain() throws Exception {
        Path dir = Files.createTempDirectory("voices");
        VoiceIndex vi = index(dir);
        VoiceIndex.Heard a = vi.identify(clip("a1", 0, 0, 2.5), "deadPC", List.of());
        assertNotNull(a.id());
        assertNull(a.name());
        VoiceIndex.Heard again = vi.identify(clip("a2", 0, 0.3, 2.0), "deadPC", List.of());
        assertEquals(a.id(), again.id());
        // A different speaker: a second voice.
        VoiceIndex.Heard b = vi.identify(clip("b1", 4, 0, 2.0), "deadPC", List.of());
        assertNotEquals(a.id(), b.id());
        assertEquals(2, vi.catalog().size());
    }

    @Test
    void tooLittleSpeechAndUnsureAddNothing() throws Exception {
        VoiceIndex vi = index(Files.createTempDirectory("voices"));
        assertNull(vi.identify(clip("short", 0, 0, 0.8), "x", List.of()).id());
        vi.identify(clip("a1", 0, 0, 2.5), "x", List.of());
        // cos(1.2) = 0.36: between UNSURE and SAME, so neither them nor someone new.
        VoiceIndex.Heard h = vi.identify(clip("unsure", 0, 1.2, 2.5), "x", List.of());
        assertNull(h.id());
        assertEquals(1, vi.catalog().size());
    }

    @Test
    void anUnnamedVoiceHeardWithOnePersonBecomesTheirs() throws Exception {
        VoiceIndex vi = index(Files.createTempDirectory("voices"));
        vi.identify(clip("a1", 0, 0, 2.5), "x", List.of("Sam"));
        vi.identify(clip("a2", 0, 0.1, 2.5), "x", List.of("Sam", "Ana"));   // two in view: no evidence
        assertNull(vi.identify(clip("a3", 0, 0.1, 2.5), "x", List.of("Sam")).name());
        assertEquals("Sam", vi.identify(clip("a4", 0, 0.1, 2.5), "x", List.of("Sam")).name());
    }

    @Test
    void enrollMatchesFirstThenAsks() throws Exception {
        VoiceIndex vi = index(Files.createTempDirectory("voices"));
        VoiceIndex.Added ask = vi.enroll(clip("a1", 0, 0, 3), null, "page");
        assertTrue(ask.ask());
        VoiceIndex.Added added = vi.enroll(clip("a1", 0, 0, 3), "Sam", "page");
        assertTrue(added.added());
        assertEquals("Sam", added.name());
        VoiceIndex.Added same = vi.enroll(clip("a2", 0, 0.1, 3), null, "page");
        assertFalse(same.added());
        assertTrue(same.said().startsWith("That's Sam"));
        VoiceIndex.Added wrong = vi.enroll(clip("a3", 0, 0.1, 3), "Ana", "page");
        assertFalse(wrong.added());
        assertTrue(wrong.said().contains("not Ana"));
        // Heard in a turn now: Sam.
        assertEquals("Sam", vi.identify(clip("a4", 0, 0.2, 2), "x", List.of()).name());
    }

    @Test
    void keptAcrossRestartsAndRenamesMerge() throws Exception {
        Path dir = Files.createTempDirectory("voices");
        VoiceIndex vi = index(dir);
        vi.enroll(clip("a1", 0, 0, 3), "Sam", "page");
        vi.enroll(clip("a2", 0, 0.9, 3), null, "page");    // a different take, kept (cos .62 < .70)
        VoiceIndex.Heard b = vi.identify(clip("b1", 4, 0, 3), "x", List.of());
        vi.name(b.id(), "Ana");
        vi.renamed("Ana", "Sam");                           // the People page merged Ana into Sam
        VoiceIndex again = index(dir);
        List<Map<String, Object>> cat = again.catalog();
        assertEquals(1, cat.size());
        assertEquals("Sam", cat.get(0).get("name"));
        assertEquals(3, ((List<?>) cat.get(0).get("clips")).size());
    }

    @Test
    void longRecordingsAreCut() {
        int rate = 16000, secs = 15;
        byte[] wav = new byte[44 + rate * 2 * secs];
        var b = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, 0x46464952); b.putInt(4, wav.length - 8); b.putInt(8, 0x45564157);
        b.putInt(12, 0x20746d66); b.putInt(16, 16); b.putShort(20, (short) 1); b.putShort(22, (short) 1);
        b.putInt(24, rate); b.putInt(28, rate * 2); b.putShort(32, (short) 2); b.putShort(34, (short) 16);
        b.putInt(36, 0x61746164); b.putInt(40, rate * 2 * secs);
        byte[] cut = VoiceIndex.shorten(wav, 10);
        assertEquals(44 + rate * 2 * 10, cut.length);
        assertEquals(rate * 2 * 10, java.nio.ByteBuffer.wrap(cut).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(40));
    }
}
