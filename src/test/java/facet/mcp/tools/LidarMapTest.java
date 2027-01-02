package facet.mcp.tools;

import facet.mcp.hub.Db;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The lidar's map as the tools tell it, with a stand-in piFacet. */
class LidarMapTest {

    static final ZoneId NY = ZoneId.of("America/New_York");
    static final long MIN = 60_000;

    @TempDir Path dir;
    long now = ZonedDateTime.of(2027, 1, 1, 14, 0, 0, 0, NY).toInstant().toEpochMilli();
    String things = "", going = "";
    boolean away, shifted;
    int asked;
    FacetNetwork net;
    RoomMemory m;

    static String t(int id, String name, int x, int y, int w, boolean here, boolean moving) {
        return "{\"id\":" + id + ",\"name\":\"" + name + "\",\"x\":" + x + ",\"y\":" + y + ",\"w\":" + w + ",\"here\":" + here + ",\"loose\":false,\"moving\":" + moving + ",\"pts\":[]}";
    }

    LidarMap map() {
        return new LidarMap(net, Db.at(dir), d -> {
            asked++;
            if (away) return null;
            try {
                return new ObjectMapper().readTree("{\"ok\":true,\"room\":{\"seconds\":90,\"moved\":" + shifted + ",\"mm\":[1,2],\"walls\":[[-2000,3000,2000,3000]],\"things\":[" + things + "]" + going + "}}");
            } catch (Exception e) { throw new IllegalStateException(e); }
        }, () -> now);
    }

    @BeforeEach
    void make() {
        net = new FacetNetwork(false) {
            @Override public List<Device> devices() {
                return List.of(new Device("piFacet camera", "10.0.0.9", 8081, "camera", "Office", "", "", List.of("camera", "lidar"), "", ""),
                        new Device("Eye", "10.0.0.8", 80, "camera", "Kids", "", "", List.of("camera"), "", ""));
            }
        };
        CameraTool cams = new CameraTool(dir.toString(), net);
        Embedder meaning = texts -> texts.stream().map(t -> t.contains("chair") || t.contains("seat") ? new float[]{1, 0} : t.contains("drum") ? new float[]{-1, 0} : new float[]{0, 1}).toArray(float[][]::new);
        m = new RoomMemory(cams, meaning, Db.at(dir), null, 30 * MIN, () -> now, NY);
        m.lidar(map());
    }

    @Test
    void saysWhereByWhatIsNear() {
        things = t(1, "my chair", 1000, 0, 400, true, false) + "," + t(2, "the desk", 1000, 900, 800, true, false) + "," + t(3, "", 300, 0, 400, true, true)
                + "," + t(4, "shelf", -1500, 2800, 400, true, false);
        assertEquals("The chair, in the Office: by the desk, about 3.3 ft from piFacet, there right now (measured by a lidar).", m.find("my chair"));
        assertTrue(m.find("seat").startsWith("Closest to \"seat\":\nThe chair, in the Office"), m.find("seat"));
        assertTrue(m.find("shelf").contains("near a wall"), m.find("shelf"));
        assertTrue(m.find("drum kit").contains("haven't noticed"));
        assertEquals(3, m.describe("office").lines().filter(l -> l.contains("lidar")).count(), m.describe("office"));
        assertFalse(m.describe("kids").contains("lidar"));
        assertEquals(1, asked, "one read covers questions close together, and only of the device with a lidar");
    }

    @Test
    void whatGoesOnIsToldAndNotKept() {
        going = ",\"now\":[{\"name\":\"Sam\",\"doing\":\"sitting in the chair\",\"since_s\":300},{\"name\":\"\",\"doing\":\"by the shelf\",\"since_s\":5}],"
                + "\"lately\":[{\"text\":\"Sam sat down in the chair\",\"ago_s\":300},{\"text\":\"the door was opened\",\"ago_s\":9000}]";
        LidarMap map = map();
        PeopleBoard board = new PeopleBoard(() -> now);
        board.lidar(map);
        assertEquals("In the Office: Sam is sitting in the chair (5 minutes so far).", board.whereTool("sam"));
        assertTrue(board.whereTool(null).contains("someone is by the shelf (less than a minute so far)"));
        assertTrue(board.whereTool("Ana").startsWith("No Facet has seen Ana"));
        assertEquals(List.of("In the Office: Sam sat down in the chair, 5 minutes ago."), map.goingOn("office", true).subList(2, 3));
        assertEquals(3, map.goingOn("office", true).size(), "not what's long ago");
        assertTrue(map.goingOn("kids", true).isEmpty());
        assertTrue(m.describe("office").startsWith("In the Office: Sam is sitting"), m.describe("office"));
        assertFalse(map.maps().toString().contains("Sam"), "never written down");
        away = true;
        now += MIN;
        assertTrue(map.goingOn("", true).isEmpty(), "the device is off: nobody knows");
    }

    @Test
    void aCamerasGuessesAndDoors() {
        String g = "{\"id\":%d,\"name\":\"\",\"guess\":\"%s\",\"votes\":%d,\"part\":%d,\"kind\":\"%s\",\"state\":\"%s\",\"x\":%d,\"y\":0,\"w\":400,\"here\":true,\"moving\":false}";
        things = String.join(",", g.formatted(1, "drum kit", 2, 0, "object", "", 1000), g.formatted(-7, "door", 3, 0, "door", "closed", -2500),
                g.formatted(3, "chair", 1, 0, "furniture", "", 1800), g.formatted(4, "drum kit", 2, 1, "object", "", 1300));
        assertEquals("The drum kit, in the Office: about 3.3 ft from piFacet, there right now (measured by a lidar; a camera's guess at what it is).", m.find("drum kit"));
        assertTrue(m.find("door").contains("from piFacet, closed, there right now"), m.find("door"));
        assertTrue(m.find("chair").contains("haven't noticed"), "seen once isn't settled: " + m.find("chair"));
    }

    @Test
    void aLandmarkOutOfSightForAMomentStillCounts() {
        things = t(1, "chair", 1000, 0, 400, true, false) + "," + t(2, "desk", 1000, 900, 800, true, false);
        m.find("chair");
        things = t(1, "chair", 1000, 0, 400, true, false) + "," + t(2, "desk", 1000, 900, 800, false, false);
        now += MIN;
        assertTrue(m.find("chair").contains("by the desk"), m.find("chair"));
        now += 20 * MIN;
        assertFalse(m.find("chair").contains("by the desk"), m.find("chair"));
    }

    @Test
    void aMoveIsTold() {
        things = t(1, "chair", 1000, 0, 400, true, false) + "," + t(2, "desk", 1000, 900, 800, true, false);
        m.find("chair");
        now += 10 * MIN;
        things = t(1, "chair", 0, 2000, 400, true, true);
        assertTrue(m.find("chair").contains("being moved right now"), m.find("chair"));
        now += 10 * MIN;
        things = t(1, "chair", -1800, 1000, 400, true, false) + "," + t(2, "desk", 1000, 900, 800, true, false);
        String said = m.find("chair");
        assertTrue(said.contains("It has moved: until 20 minutes ago it was by the desk"), said);
        now += 10 * MIN;
        things = t(1, "chair", -1750, 1050, 400, true, false);                      // a nudge isn't a move
        assertTrue(m.find("chair").contains("until 30 minutes ago it was by the desk"), m.find("chair"));
    }

    @Test
    void keptWhileTheDeviceIsAwayAndOverARestart() {
        things = t(1, "chair", 1000, 0, 400, true, false);
        m.find("chair");
        away = true;
        now += 20 * MIN;
        m.lidar(map());
        assertTrue(m.find("chair").contains("last seen there 20 minutes ago"), m.find("chair"));
        away = false;
        now += 20 * MIN;
        things = t(1, "chair", 1000, 0, 400, false, false);                         // on the map, not in sight
        assertTrue(m.find("chair").contains("last seen there 40 minutes ago"), m.find("chair"));
    }

    @Test
    void startingOverForgetsAndAShiftedLidarIsSaid() {
        things = t(1, "chair", 1000, 0, 400, true, false);
        shifted = true;
        assertTrue(m.find("chair").contains("may have been moved"));
        things = "";
        now += MIN;
        assertFalse(m.find("chair").contains("lidar"), m.find("chair"));
    }

    @Test
    void thingsWithoutANameArentKept() {
        things = t(3, "", 300, 0, 400, true, true);
        LidarMap l = map();
        JsonNode kept = l.maps().path("piFacet camera");
        assertEquals(0, kept.path("things").size());
        assertEquals(1, kept.path("walls").size());
        assertEquals("Office", kept.path("room").asText());
    }
}
