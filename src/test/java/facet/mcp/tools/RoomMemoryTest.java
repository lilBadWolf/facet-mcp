package facet.mcp.tools;

import facet.mcp.hub.Db;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The room memory with a stand-in camera and vision model. */
class RoomMemoryTest {

    static final ZoneId NY = ZoneId.of("America/New_York");
    static final long MIN = 60_000;
    static final String BASE = o("drum kit", "by the window", 234, 264, 701, 700) + "," + o("guitar", "against the wall", 0, 225, 112, 512) + ","
            + o("mini fridge", "on a white stand", 696, 350, 915, 582) + "," + o("lamp", "on top of the fridge", 692, 188, 775, 356);

    @TempDir Path dir;
    long now = ZonedDateTime.of(2026, 12, 24, 14, 0, 0, 0, NY).toInstant().toEpochMilli();
    String answer = room(BASE);
    int asked;
    Color light = Color.GRAY;
    boolean broken;
    RoomMemory m;

    static String o(String name, String where, int... b) {
        return "{\"name\":\"" + name + "\",\"where\":\"" + where + "\",\"look\":\"black\",\"box\":[" + b[0] + "," + b[1] + "," + b[2] + "," + b[3] + "]}";
    }
    static String room(String objects) { return "```json\n{\"usable\":true,\"summary\":\"A music room. A man sits at a desk.\",\"objects\":[" + objects + "]}\n```"; }

    @BeforeEach
    void make() {
        CameraTool cams = new CameraTool(dir.toString(), new FacetNetwork(false)) {
            @Override public synchronized List<Camera> all() { return List.of(new Camera("Eye", "http://x/capture", "Office", ""), new Camera("Kids", "http://y/capture", "Kids", "")); }
            @Override public String snapshot(Camera c) throws IOException {
                if (broken) throw new IOException("gone");
                BufferedImage img = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < 48; y++) for (int x = 0; x < 64; x++) img.setRGB(x, y, light.getRGB());
                return Base64.getEncoder().encodeToString(jpeg(img, 0.9f));
            }
        };
        Embedder meaning = texts -> texts.stream().map(t -> t.contains("fridge") ? new float[]{1, 0} : t.contains("icebox") ? new float[]{.9f, .1f} : t.contains("key") ? new float[]{-1, 0} : new float[]{0, 1}).toArray(float[][]::new);
        m = new RoomMemory(cams, meaning, Db.at(dir), j -> { asked++; return answer; }, 30 * MIN, () -> now, NY);
    }

    void look(String objects) { now += 30 * MIN; answer = room(objects); assertTrue(m.lookNow("Eye").startsWith("Looked"), "a look"); }

    @Test
    void camerasAreOffUntilSwitchedOnAndOffForgets() {
        m.tick();
        assertEquals(0, asked);
        assertTrue(m.describe("office").startsWith("No camera is remembering"));
        assertTrue(m.lookNow("Eye").contains("isn't switched on"));
        m.set("eye", true);
        m.tick();
        assertEquals(1, asked, "only the one that's on");
        assertTrue(m.find("lamp").contains("on top of the fridge"), m.find("lamp"));
        m.set("Eye", false);
        assertTrue(m.spots(null).isEmpty() && m.cams().isEmpty());
        assertTrue(m.set("Nope", true).startsWith("No camera called"));
    }

    @Test
    void describesTheRoomWithoutPeople() {
        m.set("Eye", true);
        look(BASE + "," + o("man", "at the desk", 400, 100, 600, 900));
        now += 5 * MIN;
        String s = m.describe("the office");
        assertTrue(s.contains("in the Office 5 minutes ago: A music room.") && s.contains("guitar (against the wall)"), s);
        assertFalse(s.contains("man"), s);
        assertTrue(m.describe("garage").contains("Known: Office"));
    }

    @Test
    void theSameSpotIsTheSameThingWhateverItsCalled() {
        m.set("Eye", true);
        look(BASE);
        look(BASE.replace("mini fridge", "refrigerator").replace("696,350,915,582", "694,350,917,580"));
        assertEquals(4, m.spots("Eye").size());
        assertTrue(m.find("my refrigerator").startsWith("The refrigerator, in the Office"), m.find("refrigerator"));
        assertTrue(m.find("mini fridge").startsWith("The refrigerator"), "by its earlier name");
        assertTrue(m.find("icebox").startsWith("Closest to \"icebox\":\nThe refrigerator"), m.find("icebox"));
        assertTrue(m.find("keys").contains("haven't noticed any"));
    }

    @Test
    void saysWhenSomethingMoved() {
        m.set("Eye", true);
        String desk = o("coffee mug", "on the desk", 100, 800, 140, 850), shelf = o("mug", "on the shelf", 900, 100, 940, 150);
        look(BASE + "," + desk);
        look(BASE + "," + desk);                                        // 3:00 PM
        look(BASE + "," + shelf);
        assertFalse(m.find("mug").contains("moved"), "one look isn't enough");
        look(BASE + "," + shelf);
        String s = m.find("mug");
        assertTrue(s.contains("on the shelf") && s.contains("It has moved: until 3:00 PM it was on the desk"), s);
        assertEquals(1, s.lines().count(), s);
        look(BASE);
        s = m.find("mug");
        assertTrue(s.contains("on the shelf") && s.contains("hasn't seen it there since"), s);
    }

    @Test
    void twoOfAKindHaveNotMoved() {
        m.set("Eye", true);
        String a = o("mug", "on the desk", 100, 800, 140, 850), b = o("mug", "on the shelf", 900, 100, 940, 150);
        look(BASE + "," + a);
        look(BASE + "," + a + "," + b);
        look(BASE + "," + b);
        assertFalse(m.find("mug").contains("moved"), m.find("mug"));
    }

    @Test
    void aMovedCameraIsNotAMovedRoom() {
        m.set("Eye", true);
        look(BASE);
        look(BASE);
        String turned = o("drum kit", "by the window", 0, 0, 200, 200) + "," + o("guitar", "against the wall", 400, 700, 500, 990) + ","
                + o("mini fridge", "on a white stand", 100, 800, 200, 900) + "," + o("lamp", "on top of the fridge", 200, 600, 260, 690);
        look(turned);
        look(turned);
        assertFalse(m.find("guitar").contains("moved"), m.find("guitar"));
        assertEquals(1, m.find("guitar").lines().count());
    }

    @Test
    void waitsWhileSomeoneTalksAndKeepsWhatItKnewWhenALookFails() {
        m.set("Eye", true);
        m.talking();
        m.tick();
        assertEquals(0, asked);
        now += 3 * MIN;
        m.tick();
        assertEquals(1, asked);
        now += 5 * MIN;
        m.tick();
        assertEquals(1, asked, "not due yet");
        now += 30 * MIN;
        light = Color.BLACK;
        assertEquals("Too dark to see.", m.lookNow("Eye"));
        assertEquals(1, asked, "the model isn't asked about a black picture");
        light = Color.GRAY;
        broken = true;
        assertEquals("The camera didn't answer.", m.lookNow("Eye"));
        broken = false;
        answer = "sorry";
        assertEquals("The vision model didn't answer.", m.lookNow("Eye"));
        assertEquals("The vision model didn't answer.", m.list().get(0).get("note"));
        assertTrue(m.find("lamp").contains("on top of the fridge"));
        assertEquals(false, new ArrayList<>(m.list()).get(1).get("on"));
    }
}
