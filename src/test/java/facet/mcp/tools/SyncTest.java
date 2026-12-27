package facet.mcp.tools;

import facet.mcp.hub.Db;
import facet.mcp.hub.Sync;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Two servers' data folders kept in step by hand: A's changes fed to B and back (no HTTP). */
@SuppressWarnings("unchecked")
class SyncTest {

    @TempDir Path a;
    @TempDir Path b;
    private final ObjectMapper json = new ObjectMapper();

    record Side(Sync sync, FaceIndex faces, VoiceIndex voices, ReminderTool reminders, MemoryTool memory, Db db) {}

    private Side side(Path dir) {
        FaceIndex f = new FaceIndex(dir.toString());
        VoiceIndex v = new VoiceIndex(dir.toString(), wav -> new VoiceIndex.Print(new float[]{1, 0, 0}, 3));
        ReminderTool r = new ReminderTool(dir.resolve("reminders.json"), ZoneId.of("UTC"), null);
        MemoryTool m = new MemoryTool(dir.toString());
        return new Side(new Sync(dir.toString(), List.of(), "k", f, v, r, null, null), f, v, r, m, Db.at(dir));
    }

    /** Everything one side has that the other hasn't seen: since 0 each time (the sync skips what it has). */
    private void feed(Side from, Side to) throws Exception {
        JsonNode page = json.valueToTree(from.sync().changes(0));
        Method take = Sync.class.getDeclaredMethod("take", JsonNode.class, long.class, long.class);
        take.setAccessible(true);
        take.invoke(to.sync(), page.path("items"), 0L, page.path("next").asLong());
    }

    private int count(Db db, String sql) throws Exception {
        synchronized (db) {
            try (var st = db.conn().createStatement(); var r = st.executeQuery(sql)) { r.next(); return r.getInt(1); }
        }
    }

    private void addPerson(Db db, String name, byte[] jpeg) throws Exception {
        synchronized (db) {
            try (var st = db.conn().createStatement()) {
                st.executeUpdate("INSERT INTO people (name, first, last, seen) VALUES ('" + name + "', 1, 2, 3)");
            }
            try (var p = db.conn().prepareStatement("INSERT INTO shots (person, file, at, px, src, v) VALUES (last_insert_rowid(), 1, 5, 80, 'cam', ?)")) {
                p.setBytes(1, Db.blob(new float[]{0.5f, 0.5f})); p.executeUpdate();
            }
            try (var p = db.conn().prepareStatement("INSERT INTO face_images (person, file, jpeg) SELECT person, 1, ? FROM shots ORDER BY id DESC LIMIT 1")) {
                p.setBytes(1, jpeg); p.executeUpdate();
            }
        }
    }

    @Test
    void aCharactersOwnMemoriesTravelAsThatAndStayThat() throws Exception {
        Side A = side(a), B = side(b);
        A.memory().moment("ada", "Lena and I had tea.", "Lena", "Kitchen", true);
        A.memory().remember("The user likes tea.", null, null);
        feed(A, B);
        assertTrue(B.memory().recall("tea", "ada", 5).contains("your own memory, today, in the Kitchen"));
        // A peer that doesn't know the kinds sends the row back without one: it's still a diary line.
        JsonNode page = json.valueToTree(B.sync().changes(0));
        for (JsonNode it : page.path("items")) if (it.path("data") instanceof com.fasterxml.jackson.databind.node.ObjectNode o && o.has("kind")) {
            o.remove("kind"); o.remove("place"); o.put("text", "Lena and I had green tea.");
            ((com.fasterxml.jackson.databind.node.ObjectNode) it).put("updated", System.currentTimeMillis() + 60_000);
        }
        Method take = Sync.class.getDeclaredMethod("take", JsonNode.class, long.class, long.class);
        take.setAccessible(true);
        take.invoke(A.sync(), page.path("items"), 0L, page.path("next").asLong());
        assertTrue(A.memory().recall("tea", "ada", 5).contains("in the Kitchen): Lena and I had green tea."));
    }

    @Test
    void whatIsntAFaceTravelsAndSoDoesTakingItBack() throws Exception {
        Side A = side(a), B = side(b);
        synchronized (A.db()) {
            try (var p = A.db().conn().prepareStatement("INSERT INTO not_faces (at, src, v, jpeg) VALUES (5, 'Desk', ?, ?)")) {
                p.setBytes(1, Db.blob(new float[128])); p.setBytes(2, new byte[]{1, 2}); p.executeUpdate();
            }
        }
        feed(A, B);
        assertEquals("Desk", B.faces().notFaces().get(0).get("from"));
        int n = (Integer) B.faces().notFaces().get(0).get("id");
        assertArrayEquals(new byte[]{1, 2}, B.faces().notFaceImage(n).orElseThrow());
        Thread.sleep(5);
        B.faces().faceAfterAll(n);
        feed(B, A);
        assertTrue(A.faces().notFaces().isEmpty());
    }

    @Test
    void anEditedMemoryTravels() throws Exception {
        Side A = side(a), B = side(b);
        A.memory().moment("ada", "Lena and I had tea.", "Lena", "Kitchen", false);
        feed(A, B);
        Thread.sleep(5);
        assertEquals("Saved.", A.memory().edit(1, "Lena and I had coffee.", true, null));
        feed(A, B);
        assertEquals(1, B.memory().own().get("ada").size());
        assertEquals("Lena and I had coffee.", B.memory().own().get("ada").get(0).text());
        assertEquals("keep", B.memory().own().get("ada").get(0).kind());
    }

    @Test
    void peopleMemoriesAndRemindersTravelBothWaysAndDeletionsFollow() throws Exception {
        Side A = side(a), B = side(b);
        addPerson(A.db(), "Lena", new byte[]{1, 2, 3});
        A.faces().syncApply(() -> { });                       // the catalog reads the new rows
        A.memory().remember("likes tea", "Lena", null);
        A.reminders().set("water the plants", "in 2 hours");
        B.memory().remember("has a cat", null, null);

        feed(A, B);
        feed(B, A);
        assertTrue(B.faces().knows("Lena"), "the person arrived");
        assertEquals(1, count(B.db(), "SELECT COUNT(*) FROM face_images"), "with the picture");
        assertEquals(2, count(B.db(), "SELECT COUNT(*) FROM memories"));
        assertEquals(2, count(A.db(), "SELECT COUNT(*) FROM memories"));
        assertTrue(B.reminders().list().contains("water the plants"));

        // Settled: more rounds change nothing (no ping-pong).
        feed(A, B); feed(B, A);
        long before = count(A.db(), "SELECT MAX(seq) FROM sync_meta"), beforeB = count(B.db(), "SELECT MAX(seq) FROM sync_meta");
        feed(A, B); feed(B, A); feed(A, B);
        A.sync().scan(); B.sync().scan();
        feed(A, B); feed(B, A);
        assertEquals(before, count(A.db(), "SELECT MAX(seq) FROM sync_meta"), "A settled");
        assertEquals(beforeB, count(B.db(), "SELECT MAX(seq) FROM sync_meta"), "B settled");
        assertEquals(2, count(B.db(), "SELECT COUNT(*) FROM memories"), "no copies");
        assertEquals(1, count(B.db(), "SELECT COUNT(*) FROM people"));

        // A rename on B reaches A; forgetting on A reaches B.
        int id = (int) B.faces().catalog().get(0).get("id");
        Thread.sleep(5);
        B.faces().name(id, "Lena S");
        feed(B, A);
        assertTrue(A.faces().knows("Lena S"), "renamed there");
        A.faces().forget("Lena S");
        A.reminders().cancel(null, "plants");
        feed(A, B);
        assertFalse(B.faces().knows("Lena S"), "forgotten there");
        assertEquals(0, count(B.db(), "SELECT COUNT(*) FROM face_images"));
        assertFalse(B.reminders().list().contains("plants"));
        feed(B, A);
        assertFalse(A.faces().knows("Lena S"), "and it doesn't come back");
        assertTrue(before > 0);
    }

    @Test
    void voicesAndTheirRecordingsTravel() throws Exception {
        Side A = side(a), B = side(b);
        A.voices().enroll(new byte[]{9, 9, 9, 9}, "Sam", "test");
        feed(A, B);
        assertTrue(B.voices().names().contains("Sam"), "the voice arrived");
        assertEquals(1, count(B.db(), "SELECT COUNT(*) FROM voice_clips WHERE wav IS NOT NULL"), "with its recording");
        int id = (int) B.voices().catalog().get(0).get("id");
        B.voices().remove(id);
        feed(B, A);
        assertFalse(A.voices().names().contains("Sam"), "removed there too");
    }

    private RoomMemory rooms(Side s, String[] answer, long[] now) {
        CameraTool cams = new CameraTool(s.db().dir().toString(), new FacetNetwork(false)) {
            @Override public synchronized List<Camera> all() { return List.of(new Camera("Eye", "http://x/capture", "Office", "")); }
            @Override public String snapshot(Camera c) throws java.io.IOException {
                var img = new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB);
                for (int i = 0; i < 1024; i++) img.setRGB(i % 32, i / 32, 0x808080);
                return java.util.Base64.getEncoder().encodeToString(jpeg(img, 0.9f));
            }
        };
        return new RoomMemory(cams, null, s.db(), j -> answer[0], 1_800_000, () -> now[0], ZoneId.of("UTC"));
    }

    private static String thing(String name, String where, String box) {
        return "{\"usable\":true,\"summary\":\"An office.\",\"objects\":[{\"name\":\"" + name + "\",\"where\":\"" + where + "\",\"look\":\"red\",\"box\":[" + box + "]}]}";
    }

    @Test
    void whatTheRoomsLookLikeTravelsAndOnlyOneServerLooks() throws Exception {
        Side A = side(a), B = side(b);
        String[] answer = {thing("mug", "on the desk", "100,100,150,160")};
        long[] now = {System.currentTimeMillis()};
        RoomMemory ra = rooms(A, answer, now), rb = rooms(B, answer, now);
        ra.set("Eye", true);
        ra.lookNow("Eye");
        feed(A, B);
        assertTrue(rb.find("mug").contains("on the desk"), rb.find("mug"));
        assertTrue(rb.describe("office").contains("An office."), rb.describe("office"));

        // A is away: B looks, and A has it afterwards, as the same mug.
        now[0] += 1_800_000;
        answer[0] = thing("cup", "by the lamp", "102,100,151,161");
        Thread.sleep(5);
        rb.lookNow("Eye");
        feed(B, A);
        assertTrue(ra.find("cup").contains("by the lamp"), ra.find("cup"));
        assertEquals(1, count(A.db(), "SELECT COUNT(*) FROM room_things"), "one mug");
        feed(A, B); feed(B, A);
        long seq = count(A.db(), "SELECT MAX(seq) FROM sync_meta");
        feed(A, B); feed(B, A);
        assertEquals(seq, count(A.db(), "SELECT MAX(seq) FROM sync_meta"), "settled");

        // It was switched on at A, so B leaves the looking to it while it's online.
        assertFalse(B.sync().othersLook("Eye"), "A not heard from");
        var peer = Class.forName("facet.mcp.hub.Sync$Peer").getDeclaredConstructors()[0];
        peer.setAccessible(true);
        var by = Sync.class.getDeclaredField("byNode");
        by.setAccessible(true);
        ((Map<String, Object>) by.get(B.sync())).put(A.sync().node(), peer.newInstance("http://a", System.currentTimeMillis(), List.of()));
        ((Map<String, Object>) by.get(A.sync())).put(B.sync().node(), peer.newInstance("http://b", System.currentTimeMillis(), List.of()));
        assertTrue(B.sync().othersLook("Eye"));
        assertFalse(A.sync().othersLook("Eye"));

        // Off on B is off, and forgotten, on A; on again reaches it too.
        Thread.sleep(5);
        rb.set("Eye", false);
        feed(B, A);
        assertEquals(0, count(A.db(), "SELECT COUNT(*) FROM room_cams") + count(A.db(), "SELECT COUNT(*) FROM room_things"));
        feed(A, B);
        assertEquals(0, count(B.db(), "SELECT COUNT(*) FROM room_cams"), "stays off");
        Thread.sleep(5);
        rb.set("Eye", true);
        feed(B, A);
        assertEquals(1, count(A.db(), "SELECT COUNT(*) FROM room_cams"));
    }

    @Test
    void aCameraSwitchedOnAtBothServersIsOne() throws Exception {
        Side A = side(a), B = side(b);
        String[] answer = {""};
        long[] now = {System.currentTimeMillis()};
        rooms(A, answer, now).set("Eye", true);
        rooms(B, answer, now).set("Eye", true);
        A.sync().scan(); B.sync().scan();
        feed(A, B); feed(B, A); feed(A, B); feed(B, A);
        assertEquals(1, count(A.db(), "SELECT COUNT(*) FROM room_cams"));
        assertEquals(1, count(B.db(), "SELECT COUNT(*) FROM room_cams"));
    }

    @Test
    void aMessageKeyIsStable() {
        assertEquals(Sync.messageKey("Kitchen", "Sam", "hi", 5), Sync.messageKey("Kitchen", "Sam", "hi", 5));
        assertNotEquals(Sync.messageKey("Kitchen", "Sam", "hi", 5), Sync.messageKey("Kitchen", "Sam", "hi", 6));
    }

    @Test
    void aPeersFaceListSaysWhoCanSayIt() throws Exception {
        Method serves = Sync.class.getDeclaredMethod("serves", List.class, String.class);
        serves.setAccessible(true);
        List<Map<String, String>> faces = List.of(Map.of("name", "Office Facet", "room", "Office", "persona", "house", "personaName", "Mr. House"));
        assertEquals(true, serves.invoke(null, faces, null));
        assertEquals(true, serves.invoke(null, faces, "office"));
        assertEquals(true, serves.invoke(null, faces, "House"));
        assertEquals(false, serves.invoke(null, faces, "Kitchen"));
        assertEquals(false, serves.invoke(null, List.of(), null));
    }
}
