package facet.mcp.tools;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Facets and cameras against a stand-in Facet and camera (a local HTTP server). */
class FacetCameraTest {

    HttpServer server;
    int port;
    final List<String> relayed = new ArrayList<>();
    String persona = "{\"id\":\"viktor\",\"name\":\"Viktor\"}";
    byte[] picture;
    boolean asleep;

    @BeforeEach
    void start() throws Exception {
        BufferedImage img = new BufferedImage(1600, 1200, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ImageIO.write(img, "jpeg", bo);
        picture = bo.toByteArray();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/info", ex -> {
            byte[] b = ("{\"device\":\"facet\",\"kind\":\"face\",\"room\":\"Kitchen\",\"asleep\":" + asleep + ",\"persona\":" + persona + "}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/api/relay", ex -> {
            relayed.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] b = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/capture", ex -> {
            ex.sendResponseHeaders(200, picture.length);
            ex.getResponseBody().write(picture);
            ex.close();
        });
        server.createContext("/notapicture", ex -> {
            byte[] b = "secret page".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stop() { server.stop(0); }

    FacetNetwork network() {
        FacetNetwork net = new FacetNetwork(false);
        // The announcement is stale (it said House); /api/info says Viktor is showing now.
        net.add(new FacetNetwork.Device("Kitchen Facet", "127.0.0.1", port, "face", "", "house", "Mr. House",
                List.of("speak", "listen", "screen"), "", ""));
        return net;
    }

    @Test
    void listShowsWhoIsWhereLive() {
        String out = new FacetTool(network()).list();
        assertTrue(out.contains("Viktor, on the Facet \"Kitchen Facet\", in the Kitchen"), out);
        assertTrue(out.contains("Can: speak, listen, screen"), out);
    }

    @Test
    void tellFindsThePersonaAndRelays() {
        FacetTool tool = new FacetTool(network());
        String out = tool.tell("Viktor", "Dinner is ready.", "House", null);
        assertTrue(out.startsWith("Done: Viktor in the Kitchen"), out);
        assertEquals(1, relayed.size());
        assertTrue(relayed.get(0).contains("\"from\":\"House\"") && relayed.get(0).contains("\"message\":\"Dinner is ready.\""), relayed.get(0));
        assertTrue(tool.tell("the kitchen", "Hi.", "House", null).startsWith("Done"), "by room");
    }

    @Test
    void tellSaysWhoIsOnWhenNobodyMatches() {
        String out = new FacetTool(network()).tell("Miss Minutes", "Hi.", "House", null);
        assertTrue(out.contains("No Facet is showing Miss Minutes") && out.contains("Viktor, in the Kitchen"), out);
        assertTrue(relayed.isEmpty());
    }

    @Test
    void aMessageIsKeptUntilThePersonaComesOn(@TempDir Path dir) {
        FacetTool tool = new FacetTool(dir.toString(), network());
        String out = tool.tell("Miss Minutes", "The meeting moved to three.", "House", null);
        assertTrue(out.contains("The message is kept"), out);
        tool.deliverHeld();
        assertTrue(relayed.isEmpty(), "still not on");
        // Saved: a restarted server still has it.
        assertEquals(1, new FacetTool(dir.toString(), network()).held().size());

        persona = "{\"id\":\"miss_minutes\",\"name\":\"Miss Minutes\"}";   // someone switches to her
        tool.hello();
        assertEquals(1, relayed.size());
        assertTrue(relayed.get(0).contains("Left for you at") && relayed.get(0).contains("The meeting moved to three."), relayed.get(0));
        assertTrue(relayed.get(0).contains("\"from\":\"House\""), relayed.get(0));
        assertTrue(tool.held().isEmpty());
        tool.hello();
        assertEquals(1, relayed.size(), "said once");
    }

    @Test
    void aSleepingFacetGetsItWhenItWakes() {
        FacetTool tool = new FacetTool(network());
        asleep = true;
        assertTrue(tool.list().contains("(asleep)"));
        String out = tool.tell("Viktor", "Dinner is ready.", "House", null);
        assertTrue(out.contains("asleep") && out.contains("kept"), out);
        tool.hello();
        assertTrue(relayed.isEmpty(), "not said while it sleeps");
        asleep = false;
        tool.hello();
        assertEquals(1, relayed.size());
    }

    @Test
    void anUrgentMessageWakesIt() {
        FacetTool tool = new FacetTool(network());
        asleep = true;
        assertTrue(tool.tell("Viktor", "Someone is at the door.", "House", true).startsWith("Done"));
        assertEquals(1, relayed.size());
    }

    @Test
    void theAppChecksInAndCollectsItsMessages() {
        FacetNetwork net = network();
        FacetTool tool = new FacetTool(net);
        // The desktop app shows Miss Minutes in the Bedroom.
        var first = tool.claim("Desk", "miss_minutes", "Miss Minutes", "Bedroom", false);
        assertEquals(List.of("Viktor, in the Kitchen"), first.get("others"));
        assertTrue(tool.list().contains("Miss Minutes, on the Facet \"Desk\", in the Bedroom"), tool.list());
        assertTrue(tool.tell("Miss Minutes", "The movie starts at eight.", "Viktor", null).startsWith("Done: Miss Minutes in the Bedroom"));
        assertTrue(relayed.isEmpty(), "the app collects it; nothing is POSTed");
        var next = tool.claim("Desk", "miss_minutes", "Miss Minutes", "Bedroom", false);
        assertEquals(List.of(new FacetTool.Note("Viktor", "The movie starts at eight.", false)), next.get("messages"));
        assertEquals(List.of(), tool.claim("Desk", "miss_minutes", "Miss Minutes", "Bedroom", false).get("messages"), "once");
    }

    @Test
    void aKeptMessageReachesTheAppWhenItSwitchesPersona() {
        FacetTool tool = new FacetTool(network());
        tool.claim("Desk", "house", "Mr. House", "", false);
        assertTrue(tool.tell("Yes Man", "Hello!", "Viktor", null).contains("kept"));
        var out = tool.claim("Desk", "yesman", "Yes Man", "", false);
        @SuppressWarnings("unchecked") var msgs = (List<FacetTool.Note>) out.get("messages");
        assertEquals(1, msgs.size());
        assertTrue(msgs.get(0).message().contains("Hello!") && msgs.get(0).message().contains("Left for you at"), msgs.toString());
    }

    @Test
    void tellEveryoneButTheOneAsking() {
        FacetTool tool = new FacetTool(network());
        tool.claim("Desk", "house", "Mr. House", "Office", false);
        String out = tool.tell("everyone", "Dinner is ready.", "Mr. House", null);
        assertTrue(out.startsWith("Done: passing it on now: Viktor"), out);
        assertFalse(out.contains("Mr. House"), "not back to House");
        assertEquals(1, relayed.size());
        // From the house itself (Home Assistant): every face, House's too.
        String all = tool.announce(null, "Someone is at the front door.", "The doorbell", true);
        assertTrue(all.contains("Viktor") && all.contains("Mr. House"), all);
        assertTrue(relayed.get(1).contains("\"urgent\":true"), relayed.get(1));
    }

    @Test
    void remindersForAPlace(@TempDir Path dir) {
        var now = new java.util.concurrent.atomic.AtomicReference<>(java.time.ZonedDateTime.of(2026, 12, 18, 12, 0, 0, 0, java.time.ZoneId.of("America/New_York")));
        ReminderTool r = new ReminderTool(dir.resolve("r.json"), java.time.ZoneId.of("America/New_York"), now::get);
        assertTrue(r.set("stir the soup", "in 10 minutes", "kitchen").contains("in the kitchen"));
        now.set(now.get().plusMinutes(11));
        FacetNetwork.Device office = new FacetNetwork.Device("Office Facet", "1.2.3.4", 80, "face", "Office", "house", "Mr. House", List.of(), "", "");
        FacetNetwork.Device kitchen = new FacetNetwork.Device("Kitchen Facet", "1.2.3.5", 80, "face", "Kitchen", "viktor", "Viktor", List.of(), "", "");
        assertTrue(r.claimDue("Office Facet", office, w -> true).isEmpty(), "not the kitchen");
        var due = r.claimDue("Kitchen Facet", kitchen, w -> true);
        assertEquals("stir the soup", due.get(0).get("text"));
        // Nobody in the kitchen: whoever asks gets it after a couple of minutes, saying where it was for.
        r.set("check the oven", "in 1 minute", "kitchen");
        now.set(now.get().plusMinutes(2));
        assertTrue(r.claimDue("Office Facet", office, w -> false).isEmpty(), "a moment's grace");
        now.set(now.get().plusMinutes(2));
        assertEquals("(meant for the kitchen) check the oven", r.claimDue("Office Facet", office, w -> false).get(0).get("text"));
    }

    @Test
    void theLatestPictureSaysWhoIsHere() {
        long[] now = { 1_000_000_000_000L };
        PeopleBoard b = new PeopleBoard(() -> now[0]);
        b.look("Desktop", "Office", List.of("Sam", "Ana", "Bo"), false, false);
        b.look("Shelf cam", "Office", List.of("Cy"), false, false);
        b.look("Kitchen cam", "Kitchen", List.of("Di"), false, false);
        now[0] += 60_000;
        b.look("Desktop", "Office", List.of(), false, true);
        assertTrue(b.at("Ana", "Desktop"), "a face nobody can place: probably one of them");
        b.look("Desktop", "office", List.of("Sam"), false, false);
        assertTrue(b.at("Sam", "Desktop"));
        assertFalse(b.where("Ana").orElseThrow().here());
        assertTrue(b.describe(b.where("Bo").orElseThrow()).startsWith("Bo was last seen in the Office"));
        assertTrue(b.at("Cy", "Shelf cam"), "another camera saw Cy a minute ago");
        now[0] += 90_000;
        b.look("Desktop", "Office", List.of(), false, false);
        assertFalse(b.at("Sam", "Desktop"), "nobody in the picture: nobody there");
        assertTrue(b.at("Cy", "Shelf cam"), "which that camera can't tell");
        b.look("Desktop", "Office", List.of("Sam"), false, false);
        assertFalse(b.at("Cy", "Shelf cam"), "not lately");
        assertTrue(b.at("Di", "Kitchen cam"), "another room");
        b.look("Desktop", "Office", List.of(), true, false);
        assertFalse(b.at("Sam", "Desktop"), "only a stranger there now");
    }

    @Test
    void peopleAreWhereTheyWereLastSeen() {
        var t = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        PeopleBoard board = new PeopleBoard(t::get);
        board.seen("Alex", "Desk", "Office");
        assertTrue(board.whereTool("Alex").startsWith("Alex is in the Office, since"), board.whereTool("Alex"));
        assertEquals(List.of(), board.present("Desk"), "not told to the Facet they're at");
        assertTrue(board.present("Kitchen Facet").get(0).startsWith("Alex, in the Office (since"));
        board.left("Desk", List.of("Alex"));
        assertTrue(board.whereTool("Alex").startsWith("Alex was last seen in the Office at"));
        board.seen("Alex", "Desk", "Office");
        t.addAndGet(11 * 60_000);                     // nobody's seen them for a while
        assertFalse(board.where("Alex").get().here());
        assertEquals("No Facet has seen Ana lately.", board.whereTool("Ana"));
    }

    @Test
    void aMessageForAPersonGoesWhereTheyAre() {
        FacetNetwork net = network();
        PeopleBoard board = new PeopleBoard();
        FacetTool tool = new FacetTool(null, net, new AppLink(), board);
        board.seen("Alex", "Kitchen Facet", "Kitchen");
        String out = tool.tell("Alex", "Your package is here.", "Mr. House", null);
        assertTrue(out.startsWith("Done: Alex is in the Kitchen; Viktor in the Kitchen is passing it on now."), out);
        assertEquals(1, relayed.size());
    }

    @Test
    void nextTimeYouSeeRobinTellHer() {
        FacetNetwork net = network();
        PeopleBoard board = new PeopleBoard();
        FacetTool tool = new FacetTool(null, net, new AppLink(), board);
        board.seen("Robin", "Kitchen Facet", "Kitchen");
        board.left("Kitchen Facet", List.of("Robin"));               // she was here earlier, gone now
        String out = tool.tell("Robin", "Your library book is due Friday.", "Mr. House", null);
        assertTrue(out.startsWith("Kept: it will be passed on the next time a Facet sees Robin"), out);
        tool.deliverHeld();
        assertTrue(relayed.isEmpty());
        board.seen("Robin", "Kitchen Facet", "Kitchen");             // she walks into the kitchen
        tool.deliverHeld();
        assertEquals(1, relayed.size());
        assertTrue(relayed.get(0).contains("(For Robin, who is with you now") && relayed.get(0).contains("library book"), relayed.get(0));
        assertTrue(tool.held().isEmpty());
    }

    @Test
    void theAppSharesItsCameraThroughItsWaitingRequest(@TempDir Path dir) throws Exception {
        FacetNetwork net = new FacetNetwork(false);
        AppLink link = new AppLink();
        FacetTool tool = new FacetTool(null, net, link, new PeopleBoard());
        tool.claim("Desk", "miss_minutes", "Miss Minutes", "Office", false, true);
        CameraTool cams = new CameraTool(dir.toString(), net, null, link, new PeopleBoard());
        assertTrue(cams.list().contains("\"Desk\", in the Office: the webcam on the Facet app \"Desk\""), cams.list());
        // The app's waiting request is answered with a look; it sends the picture back.
        var waiting = link.await("Desk");
        Thread app = new Thread(() -> {
            try {
                String id = (String) waiting.get(5, java.util.concurrent.TimeUnit.SECONDS).get("look");
                link.picture(id, picture);
            } catch (Exception e) { throw new RuntimeException(e); }
        });
        app.start();
        McpSchema.CallToolResult r = cams.look("Desk");
        app.join();
        assertEquals(2, r.content().size(), r.toString());
        // A message for it: the waiting request is nudged, so it checks in now.
        var next = link.await("Desk");
        tool.tell("Miss Minutes", "Hello.", "Viktor", null);
        assertEquals(Boolean.TRUE, next.get(2, java.util.concurrent.TimeUnit.SECONDS).get("nudge"));
    }

    @Test
    void nameMatching() {
        assertEquals("house", FacetNetwork.norm("Mr. House"));
        assertEquals("kitchen", FacetNetwork.norm("The Kitchen"));
    }

    @Test
    void registerListLookForget(@TempDir Path dir) throws Exception {
        CameraTool cams = new CameraTool(dir.toString(), new FacetNetwork(false));
        assertEquals("No cameras are set up yet.", cams.list());
        assertTrue(cams.register("Kitchen", "http://127.0.0.1:" + port + "/capture", "Kitchen", "the stove").startsWith("Added"));
        assertTrue(cams.register("Bad", "file:///etc/passwd", null, null).contains("http"));
        assertTrue(cams.list().contains("\"Kitchen\", in the Kitchen: the stove"));

        McpSchema.CallToolResult r = cams.look("kitchen camera");
        assertEquals(2, r.content().size());
        assertTrue(((McpSchema.TextContent) r.content().get(0)).text().contains("\"Kitchen\" camera, in the Kitchen"));
        McpSchema.ImageContent im = (McpSchema.ImageContent) r.content().get(1);
        assertEquals("image/jpeg", im.mimeType());
        BufferedImage got = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(im.data())));
        assertEquals(1024, got.getWidth(), "scaled to 1024 on the longer side");
        assertEquals(768, got.getHeight());

        assertTrue(cams.forget("Kitchen").startsWith("Removed"));
        assertEquals("No cameras are set up yet.", cams.list());
    }

    @Test
    void aCameraThatIsNotAPictureLeaksNothing(@TempDir Path dir) {
        CameraTool cams = new CameraTool(dir.toString(), new FacetNetwork(false));
        cams.register("Odd", "http://127.0.0.1:" + port + "/notapicture", null, null);
        McpSchema.CallToolResult r = cams.look(null);
        String text = ((McpSchema.TextContent) r.content().get(0)).text();
        assertTrue(text.contains("isn't working") && !text.contains("secret"), text);
    }

    @Test
    void announcedCameraNodesAreListedToo(@TempDir Path dir) {
        FacetNetwork net = new FacetNetwork(false);
        net.add(new FacetNetwork.Device("Porch cam", "127.0.0.1", port, "camera", "Porch", "", "", List.of("camera"), "the front steps", ""));
        CameraTool cams = new CameraTool(dir.toString(), net);
        assertTrue(cams.list().contains("\"Porch cam\", in the Porch: the front steps"));
        assertEquals("http://127.0.0.1:" + port + "/capture", cams.find("porch").orElseThrow().url());
    }
}
