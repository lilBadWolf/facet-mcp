package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NearTest {

    private long t = 1_000_000;
    private final FacetNetwork net = new FacetNetwork(false);
    private final Near near = new Near(net, () -> t);

    NearTest() {
        add("SenseBot D898", "Office");
        add("EyeBot 8008", "Kitchen");
        add("EyeBot C1D4", "");
    }

    private void add(String name, String room) {
        net.add(new FacetNetwork.Device(name, "10.0.0.9", 80, "sensor", room, "", "", List.of(), "", ""));
    }

    private static Near.Heard h(String name, double loss) { return new Near.Heard(Near.id(name), loss); }

    /** Says what it hears every 4 s for this long; the room at the end. */
    private String hears(String room, int seconds, Near.Heard... heard) {
        for (int s = 0; s <= seconds; s += 4) { room = (String) near.hears("Rover", room, false, List.of(heard)).get("room"); t += 4000; }
        return room;
    }

    @Test
    void theNumberIsTheOneTheDevicesSend() {
        assertEquals(0xe40c292cL, Near.id("a"));            // FNV-1a's own example
        assertEquals(Near.id("EyeBot 8008"), Near.id(" eyebot 8008 "));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFacetNearItCanBeGreetedAndOneThatMovesSaysNothingAboutTheRoom() {
        net.add(new FacetNetwork.Device("Roamer", "10.0.0.8", 80, "face", "Kitchen", "jane", "Jane", List.of(), "", ""));
        net.add(new FacetNetwork.Device("piFacet camera", "10.0.0.7", 8081, "camera", "Office", "", "", List.of(), "", ""));
        net.add(new FacetNetwork.Device("piFacet", "", 0, "face", "Office", "viktor", "Viktor", List.of(), "", ""));
        assertEquals("Office", hears("Office", 40, h("Roamer", 1), h("piFacet camera", 12)));
        var heard = (List<java.util.Map<String, Object>>) near.hears("Rover", "Office", false, List.of(h("Roamer", 1), h("piFacet camera", 12), h("SenseBot D898", 15))).get("near");
        assertEquals("Jane", heard.get(0).get("persona"));
        assertEquals(true, heard.get(0).get("moves"));
        assertEquals("piFacet", heard.get(1).get("face"));
        assertEquals(false, heard.get(1).get("moves"));
        assertFalse(heard.get(2).containsKey("face"));
    }

    @Test
    void itFollowsFromRoomToRoomButNotAtOnce() {
        String r = hears("Office", 8, h("SenseBot D898", 12), h("EyeBot 8008", 34));
        assertEquals("Office", r);
        r = hears(r, 4, h("SenseBot D898", 30), h("EyeBot 8008", 14));
        assertEquals("Office", r);                          // could be somebody in between
        r = hears(r, 8, h("SenseBot D898", 30), h("EyeBot 8008", 14));
        assertEquals("Kitchen", r);
        assertEquals("Kitchen", hears(r, 60, h("SenseBot D898", 20), h("EyeBot 8008", 18)));   // by the door: stays
    }

    @Test
    void farFromEverythingItDoesntKnow() {
        String r = hears("Office", 8, h("SenseBot D898", 12));
        assertEquals("Office", hears(r, 16));               // out of hearing for a moment
        assertEquals("", hears(r, 40, h("SenseBot D898", 44)));
        assertEquals("", hears("", 40, h("SenseBot D898", 44), h("EyeBot C1D4", 5)));   // that one has no room
        assertEquals("Office", hears("", 12, h("SenseBot D898", 15)));
    }

    @Test
    void whatItsToldStandsUntilItMoves() {
        hears("Office", 8, h("SenseBot D898", 12));
        assertEquals("Den", near.hears("Rover", "Den", true, List.of(h("SenseBot D898", 24))).get("room"));
        assertEquals("Den", hears("Den", 120, h("SenseBot D898", 22)));      // the Office's, through the wall
        assertEquals("Den", hears("Den", 120));                              // and no device of its own
        assertEquals("Office", hears("Den", 12, h("SenseBot D898", 9)));     // back in the Office
    }

    @Test
    void toldWhatItHearsItCanStillBeLost() {
        near.hears("Rover", "Office", true, List.of(h("SenseBot D898", 12)));
        assertEquals("Office", hears("Office", 8, h("SenseBot D898", 12)));
        assertEquals("", hears("Office", 40));
    }

    @Test
    void aLongTalkOrARestartIsntBeingLost() {
        hears("Office", 8, h("SenseBot D898", 12));
        t += 120_000;
        assertEquals("Office", hears("Office", 16));       // nothing heard yet, just after
        assertEquals("", hears("Office", 32));
    }

    @Test
    void movedWhileOffItCatchesUp() {
        assertEquals("Kitchen", hears("Office", 12, h("EyeBot 8008", 12)));   // what it says first is only its last room
    }

    @Test
    void aRoomSetElsewhereMeanwhileCounts() {
        hears("Office", 8, h("SenseBot D898", 12));
        assertEquals("Garage", near.hears("Rover", "Garage", false, List.of()).get("room"));
    }
}
