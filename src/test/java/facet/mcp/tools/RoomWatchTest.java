package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RoomWatchTest {

    static FacetNetwork.Device board(String name, String room, boolean asleep) {
        return new FacetNetwork.Device(name, "127.0.0.1", 9, "face", room, "house", "House", List.of("speak"), "", "", asleep);
    }

    @Test
    void onlyTheRoomHearsAndOneGreets() throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        net.add(board("Office board", "Office", true));
        net.add(board("Kitchen board", "Kitchen", false));
        net.checkIn("Desktop", "minutes", "Miss Minutes", "Office", false, true);
        AppLink link = new AppLink();
        List<String> boards = new ArrayList<>();
        RoomWatch w = new RoomWatch(net, link, new PeopleBoard(), (d, e) -> boards.add(d.name() + " " + e));

        // The app's own camera: the Office board wakes, doesn't greet; the app is told whom to greet.
        Map<String, Object> r = w.report("Desktop", "Office", "arrived", List.of("Alex"), 0);
        assertEquals(List.of("Alex"), r.get("greet"));
        assertEquals(List.of("Office board"), r.get("told"));
        Thread.sleep(200);
        assertEquals(1, boards.size(), boards.toString());
        assertTrue(boards.get(0).contains("greet=false"), boards.toString());
        assertFalse(boards.toString().contains("Kitchen"), "another room hears nothing");

        // Again soon after: Alex isn't greeted twice.
        assertEquals(List.of(), w.report("Desktop", "Office", "arrived", List.of("Alex"), 0).get("greet"));

        // A sensor (not a Facet) in the Kitchen: the Kitchen board greets the person a camera saw.
        boards.clear();
        w.report("ha:binary_sensor.kitchen", "Kitchen", "arrived", List.of("Ana"), 0);
        Thread.sleep(200);
        assertEquals(1, boards.size());
        assertTrue(boards.get(0).startsWith("Kitchen board") && boards.get(0).contains("greet=true"), boards.toString());

        // Empty: only once nothing watching the room still sees anyone.
        boards.clear();
        w.report("ha:binary_sensor.office", "Office", "here", List.of(), 0);
        w.report("Desktop", "Office", "empty", List.of(), 0);
        Thread.sleep(200);
        assertTrue(boards.isEmpty(), "the sensor still sees someone: " + boards);
        w.report("ha:binary_sensor.office", "Office", "empty", List.of(), 0);
        Thread.sleep(200);
        assertEquals(1, boards.size());
        assertTrue(boards.get(0).contains("event=empty"), boards.toString());
    }

    @Test
    void aStrangerIsAskedOnlyWhenAlone() {
        FacetNetwork net = new FacetNetwork(false);
        net.checkIn("Desktop", "minutes", "Miss Minutes", "Office", false, true);
        PeopleBoard people = new PeopleBoard();
        RoomWatch w = new RoomWatch(net, new AppLink(), people, (d, e) -> {});
        assertEquals(true, w.report("Desktop", "Office", "arrived", List.of(), 1).get("alone"));
        assertEquals(false, w.report("Desktop", "Office", "arrived", List.of(), 2).get("alone"));
        assertEquals(false, w.report("Desktop", "Office", "arrived", List.of("Ana"), 1).get("alone"));
        assertEquals(false, w.report("Desktop", "Office", "arrived", List.of(), 1).get("alone"), "Ana is still there");
    }

    @Test
    void theAppHearsOnItsWaitingRequest() throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        net.checkIn("Desktop", "minutes", "Miss Minutes", "Office", true, false);
        AppLink link = new AppLink();
        RoomWatch w = new RoomWatch(net, link, new PeopleBoard(), (d, e) -> {});
        w.report("ha:binary_sensor.office", "Office", "arrived", List.of(), 0);
        Map<String, Object> got = link.await("Desktop").get();
        @SuppressWarnings("unchecked") Map<String, Object> e = (Map<String, Object>) got.get("presence");
        assertEquals("arrived", e.get("event"));
        assertEquals(false, e.get("greet"), "nobody known: wake, no greeting");
    }

    @Test
    void aSensorWakesItsRoomAndEmptiesIt() throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        net.add(board("Office board", "Office", true));
        List<String> boards = new ArrayList<>();
        RoomWatch w = new RoomWatch(net, new AppLink(), new PeopleBoard(), (d, e) -> boards.add(d.name() + " " + e.get("event")));
        // A SenseBot's radar: no camera of its own, nobody to name (no cameras in tests).
        assertEquals(List.of("Office board"), w.reportSensor("SenseBot D898", "Office", "arrived").get("told"));
        w.reportSensor("SenseBot D898", "Office", "here");
        assertEquals(List.of("Office board"), w.reportSensor("SenseBot D898", "Office", "empty").get("told"));
        Thread.sleep(200);
        assertEquals(List.of("Office board arrived", "Office board empty"), boards);
    }

    @Test
    void aSensorSetToOneFacetTellsOnlyThatOne() throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        net.add(board("Office board", "Office", true));
        net.add(board("Desk board", "Office", true));
        List<String> boards = new ArrayList<>();
        RoomWatch w = new RoomWatch(net, new AppLink(), new PeopleBoard(), (d, e) -> boards.add(d.name() + " " + e.get("event") + " " + e.get("room")));
        assertEquals(List.of("Desk board"), w.reportFor("SenseBot D898", "", "arrived", "desk board").get("told"));
        assertEquals(List.of(), w.reportFor("SenseBot D898", "", "here", "Desk board").get("told"));
        assertEquals(List.of("Desk board"), w.reportFor("SenseBot D898", "", "empty", "Desk board").get("told"));
        assertEquals(List.of(), w.reportFor("SenseBot D898", "", "arrived", "Nobody").get("told"));
        Thread.sleep(200);
        assertEquals(List.of("Desk board arrived Office", "Desk board empty Office"), boards);
    }

    @Test
    void aSensorInAnEyeBotsEnclosureReachesTheEyeBotsFacet() throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        net.add(board("Desk board", "Office", true));
        net.add(board("Other board", "Office", true));
        net.add(new FacetNetwork.Device("Desk EyeBot", "10.0.0.9", 80, "camera", "Office", "", "", List.of("camera"), "", "/capture"));
        net.setOwner("Desk EyeBot", "Desk board");
        List<String> boards = new ArrayList<>();
        RoomWatch w = new RoomWatch(net, new AppLink(), new PeopleBoard(), (d, e) -> boards.add(d.name() + " " + e.get("event")));
        // SenseBot -> EyeBot -> Facet
        assertEquals(List.of("Desk board"), w.reportFor("SenseBot D898", "", "arrived", "Desk EyeBot", false).get("told"));
        // the EyeBot's own motion, set to its Facet
        assertEquals(List.of("Desk board"), w.reportFor("Desk EyeBot", "", "empty", "Desk board", true).get("told"));
        // an EyeBot that belongs to nobody: nobody to tell
        net.setOwner("Desk EyeBot", "");
        assertEquals(List.of(), w.reportFor("SenseBot D898", "", "arrived", "Desk EyeBot", false).get("told"));
        Thread.sleep(200);
        assertEquals(List.of("Desk board arrived", "Desk board empty"), boards);
    }
}
