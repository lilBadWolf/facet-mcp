package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** This server copies from a small stand-in for the other one, which serves its own MusicController's songs. */
class MusicCopyTest {

    @TempDir Path here, theirs;
    HttpServer peer;
    MusicController their, mine;
    MusicCopy copy;
    Object answer;                 // instead of the songs, when set
    int fetched;
    final java.util.Set<String> asked = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @BeforeEach
    void start() throws Exception {
        their = new MusicController(theirs.toString(), "Fallout");
        song("Dion - The Wanderer.mp3", 1000);
        song("deep/er/Marty Robbins - Big Iron.mp3", 2000);
        Files.createDirectories(theirs.resolve("Private"));
        Files.write(theirs.resolve("Private/not shared.mp3"), new byte[50]);
        peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        SyncController sc = new SyncController(new Sync(theirs.resolve("db").toString(), List.of("http://127.0.0.1:9"), "k", null, null, null, null, null), their);
        peer.createContext("/sync/music", x -> {
            var r = sc.music(x.getRequestHeaders().getFirst("X-Sync-Key"));
            byte[] b = new ObjectMapper().writeValueAsBytes(answer != null ? answer : r.getBody());
            x.sendResponseHeaders(r.getStatusCode().value(), b.length); x.getResponseBody().write(b); x.close();
        });
        peer.createContext("/music/file/", x -> {
            fetched++;
            String id = x.getRequestURI().getPath().substring("/music/file/".length());
            asked.add(id);
            var r = their.file(id);
            byte[] b = r.getBody() == null ? new byte[0] : r.getBody().getInputStream().readAllBytes();
            x.sendResponseHeaders(r.getStatusCode().value(), b.length == 0 ? -1 : b.length); x.getResponseBody().write(b); x.close();
        });
        peer.start();
        mine = new MusicController("", "", here.toString());
        copy = make("k");
    }

    MusicCopy make(String key) {
        return new MusicCopy(new Sync(here.toString(), List.of("http://127.0.0.1:" + peer.getAddress().getPort()), key, null, null, null, null, null), mine, here.toString());
    }

    @AfterEach
    void stop() { copy.stop(); peer.stop(0); }

    void song(String name, int size) throws Exception {
        Path p = theirs.resolve("Fallout").resolve(name);
        Files.createDirectories(p.getParent());
        byte[] b = new byte[size];
        java.util.Arrays.fill(b, (byte) size);
        Files.write(p, b);
        their.rescan();
    }

    @SuppressWarnings("unchecked")
    static TreeSet<String> ids(MusicController c) {
        c.rescan();
        Object b = c.list().getBody();
        TreeSet<String> out = new TreeSet<>();
        if (b instanceof List<?> l) for (MusicController.Song s : (List<MusicController.Song>) l) out.add(s.id() + " " + s.artist() + " " + s.title() + " " + s.folder());
        return out;
    }

    /** Sets it, and waits for the pass that follows. */
    void set(Map<String, Object> to) {
        assertEquals(200, copy.set(to).getStatusCode().value());
        copy.pass();
    }

    @Test
    void offUntilSwitchedOnThenTheSameSongsAndIds() throws Exception {
        copy.pass();
        assertEquals(404, mine.list().getStatusCode().value());
        assertEquals(0, fetched);
        set(Map.of("on", true));
        assertEquals(2, ids(mine).size());
        assertEquals(ids(their), ids(mine), "same ids, names and folders on both");
        String id = ids(mine).first().split(" ")[0];
        assertArrayEquals(their.file(id).getBody().getInputStream().readAllBytes(), mine.file(id).getBody().getInputStream().readAllBytes());
        int n = fetched;
        copy.pass();
        assertEquals(n, fetched, "what's here isn't fetched again");
        assertNull(copy.status().get("problem"));
        assertEquals(3000L, copy.status().get("bytes"));
        assertEquals(List.of(), mine.own() , "copies aren't offered for copying");
        MusicCopy again = make("k");                      // a restart
        assertEquals(true, again.status().get("on"));
        again.stop();
    }

    @Test
    void followsTheOtherServer() throws Exception {
        set(Map.of("on", true));
        song("New - One.mp3", 500);
        song("Dion - The Wanderer.mp3", 1001);
        Files.delete(theirs.resolve("Fallout/deep/er/Marty Robbins - Big Iron.mp3"));
        copy.pass();
        assertEquals(ids(their), ids(mine));
        assertEquals(1501L, copy.status().get("bytes"));
        assertFalse(Files.exists(here.resolve("music-copy/Fallout/deep")), "no empty folders left");
    }

    @Test
    void keepsTheCopiesWhenTheOtherIsAwayOrItsDiskIs() throws Exception {
        set(Map.of("on", true));
        Files.move(theirs.resolve("Fallout"), theirs.resolve("gone"));
        copy.pass();
        assertEquals(2, ids(mine).size());
        assertTrue(copy.status().get("problem").toString().contains("can't read"), copy.status().toString());
        Files.createDirectory(theirs.resolve("Fallout"));           // a mount point with nothing mounted
        copy.pass();
        assertEquals(2, ids(mine).size());
        assertTrue(copy.status().get("problem").toString().contains("no songs"));
        peer.stop(0);
        copy.pass();
        assertEquals(2, ids(mine).size());
        assertTrue(copy.status().get("problem").toString().contains("isn't answering"));
        set(Map.of("on", false));
        assertFalse(Files.exists(here.resolve("music-copy")), "off removes them, also then");
        assertEquals(404, mine.list().getStatusCode().value());
    }

    @Test
    void neverOutsideItsFolderAndNeverHalfASong() throws Exception {
        String wander = MusicController.id("Fallout/Dion - The Wanderer.mp3");
        answer = List.of(
                Map.of("id", MusicController.id("../evil.mp3"), "path", "../evil.mp3", "size", 5, "modified", 1),
                Map.of("id", MusicController.id("/evil.mp3"), "path", "/evil.mp3", "size", 5, "modified", 1),
                Map.of("id", MusicController.id("evil.sh"), "path", "evil.sh", "size", 5, "modified", 1),
                Map.of("id", "0000000000000000", "path", "other id.mp3", "size", 5, "modified", 1),
                Map.of("id", wander, "path", "Fallout/Dion - The Wanderer.mp3", "size", 999, "modified", 1));     // isn't what's sent
        set(Map.of("on", true));
        assertEquals(java.util.Set.of(wander), asked, "only the one with a proper path is asked for");
        assertTrue(ids(mine).isEmpty());
        assertFalse(Files.exists(here.resolve("evil.mp3")));
        try (var all = Files.walk(here.resolve("music-copy"))) { assertEquals(0, all.filter(Files::isRegularFile).count(), "nothing half-made is left"); }
        assertTrue(copy.status().get("problem").toString().contains("didn't come over"));
    }

    @Test
    void theLimitTheKeyAndNoPeer() throws Exception {
        assertEquals(400, copy.set(Map.of("gb", 0)).getStatusCode().value());
        java.util.ArrayList<Map<String, Object>> many = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) many.add(Map.of("id", MusicController.id(i + ".mp3"), "path", i + ".mp3", "size", MusicController.MAX_BYTES, "modified", 1));
        answer = many;
        set(Map.of("on", true, "gb", 1));
        assertEquals(20 - (int) (MusicCopy.GB / MusicController.MAX_BYTES), copy.status().get("tooMuch"));
        answer = null;
        MusicCopy wrong = make("not the key");
        wrong.pass();
        assertTrue(wrong.status().get("problem").toString().contains("401"));
        wrong.stop();
        MusicCopy alone = new MusicCopy(new Sync(here.toString(), List.of(), null, null, null, null, null, null), mine, here.toString());
        assertEquals(400, alone.set(Map.of("on", true)).getStatusCode().value());
        alone.stop();
    }

    @Test
    void itsOwnSongsComeFirst() throws Exception {
        Path own = Files.createDirectories(here.resolve("own/Fallout"));
        Files.write(own.resolve("Dion - The Wanderer.mp3"), new byte[7]);
        copy.stop();
        mine = new MusicController(here.resolve("own").toString(), "", here.toString());
        copy = make("k");
        set(Map.of("on", true));
        assertEquals(2, ids(mine).size());
        assertEquals(7, mine.file(MusicController.id("Fallout/Dion - The Wanderer.mp3")).getBody().contentLength());
        assertEquals(1, mine.own().size());
        assertEquals(2000L, copy.status().get("bytes"), "no copy of a song it has itself");
    }
}
