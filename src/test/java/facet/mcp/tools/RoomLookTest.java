package facet.mcp.tools;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Which camera a Facet looks through: its own room's, its own first, the better view of a face. */
class RoomLookTest {

    @TempDir Path dir;
    HttpServer server;
    final List<String> asked = java.util.Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", ex -> {
            String p = ex.getRequestURI().getPath();
            boolean lit = "light=1".equals(ex.getRequestURI().getQuery());
            asked.add(lit ? p + "+light" : p);
            if (p.contains("stuck")) try { Thread.sleep(6000); } catch (InterruptedException e) { return; }
            byte[] b = jpeg((p.contains("dark") || p.contains("capture")) && !lit ? Color.BLACK : Color.GRAY, p.contains("wide") ? 1000 : 640);
            ex.sendResponseHeaders(p.contains("broken") ? 500 : 200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    static byte[] jpeg(Color c, int w) throws java.io.IOException {
        BufferedImage img = new BufferedImage(w, 480, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, w, 480);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ImageIO.write(img, "jpeg", bo);
        return bo.toByteArray();
    }

    FacetNetwork net = new FacetNetwork(false);

    void face(String name, String room) {
        net.add(new FacetNetwork.Device(name, "127.0.0.1", 1, "face", room, "house", "Mr. House", List.of(), "", ""));
    }

    void camera(String name, String room, String path) {
        net.add(new FacetNetwork.Device(name, "127.0.0.1", server.getAddress().getPort(), "camera", room, "", "", List.of("camera"), "", path));
    }

    CameraTool cams() { return new CameraTool(dir.toString(), net); }

    static String text(McpSchema.CallToolResult r) { return ((McpSchema.TextContent) r.content().get(0)).text(); }

    @Test
    void itLooksInItsOwnRoomAndNowhereElse() {
        face("Board", "Office");
        camera("Kid's Cam", "Kids", "/kids");
        camera("Shelf", "Office", "/shelf");
        for (String said : new String[] { "", null, "here", "office", "the Office", "this room" }) {
            McpSchema.CallToolResult r = cams().look(said, "Board", "");
            assertTrue(text(r).contains("\"Shelf\" camera, in the Office"), said + ": " + text(r));
            assertEquals(2, r.content().size());
        }
        assertFalse(asked.contains("/kids"), asked.toString());
        assertTrue(text(cams().look("Kids", "Board", "")).contains("Kid's Cam"), "another room, when asked about");
    }

    @Test
    void noCameraInItsRoomMeansItCantSee() {
        face("Hall Board", "Hall");
        face("Lost Board", "");
        camera("Kid's Cam", "Kids", "/kids");
        assertTrue(text(cams().look("", "Hall Board", "")).contains("no camera in the Hall"));
        assertTrue(text(cams().look("", "Lost Board", "")).contains("isn't set"));
        assertTrue(text(cams().look("", "Unheard of", "")).contains("can't see"));
        assertTrue(asked.isEmpty(), asked.toString());
    }

    @Test
    void nobodyInParticularAskingHasToSayWhich() {
        camera("Kid's Cam", "Kids", "/kids");
        camera("Shelf", "Office", "/shelf");
        assertTrue(text(cams().look(null)).startsWith("Say which camera"), text(cams().look(null)));
        assertTrue(asked.isEmpty());
    }

    @Test
    void itsOwnCameraComesFirstUnlessItShowsNothing() {
        face("Board", "Office");
        camera("Wide", "Office", "/wide");
        camera("Mine", "", "/mine");
        net.setOwner("Mine", "Board");
        assertTrue(text(cams().look("", "Board", "")).contains("\"Mine\""), "assigned, though it has no room of its own");
        camera("Mine", "", "/dark");
        assertTrue(text(cams().look("", "Board", "")).contains("\"Wide\""), "its own is dark");
        camera("Mine", "", "/broken");
        assertTrue(text(cams().look("", "Board", "")).contains("\"Wide\""), "its own is broken");
    }

    @Test
    void theAppKeepsItsOwnPictureWhenNoneIsBetter() throws Exception {
        camera("Wide", "Office", "/wide");
        CameraTool.Looked l = cams().look(jpeg(Color.GRAY, 640), "Desk", "Office");
        assertTrue(l.own() && l.picture() == null, l.toString());
        l = cams().look(jpeg(Color.BLACK, 640), "Desk", "Office");
        assertFalse(l.own());
        assertTrue(l.camera().equals("Wide") && l.picture().startsWith("data:image/jpeg;base64,"));
        assertTrue(cams().look(jpeg(Color.BLACK, 640), "Desk", "Hall").own(), "nothing else in the Hall");
    }

    @Test
    void anEyeBotsLightComesOnWhenItsTooDark() throws Exception {
        face("Board", "Office");
        camera("EyeBot", "Office", "/capture");
        McpSchema.CallToolResult r = cams().look("", "Board", "");
        assertTrue(text(r).contains("\"EyeBot\"") && text(r).contains("its light came on"), text(r));
        assertEquals(List.of("/capture", "/capture+light"), asked);
        // The app, in the dark: the EyeBot's lit picture instead of its own.
        CameraTool.Looked l = cams().look(jpeg(Color.BLACK, 640), "Desk", "Office");
        assertEquals("EyeBot", l.camera());
        // Light enough by another camera: no light.
        asked.clear();
        camera("Shelf", "Office", "/shelf");
        assertTrue(text(cams().look("", "Board", "")).contains("\"Shelf\""));
        assertFalse(asked.contains("/capture+light"), asked.toString());
    }

    @Test
    void aCameraThatDoesntAnswerHoldsNobodyUp() {
        face("Board", "Office");
        camera("Stuck", "Office", "/stuck");
        camera("Shelf", "Office", "/shelf");
        CameraTool c = cams();
        long t0 = System.currentTimeMillis();
        assertTrue(text(c.look("", "Board", "")).contains("\"Shelf\""));
        assertTrue(System.currentTimeMillis() - t0 < 4000, "a moment's grace");
        t0 = System.currentTimeMillis();
        assertTrue(text(c.look("", "Board", "")).contains("\"Shelf\""));
        assertTrue(System.currentTimeMillis() - t0 < 1500, "and not waited for the next time");
    }

    @Test
    void noLightComesOnInARoomNobodyIsAskingFrom() {
        face("Board", "Office");
        camera("EyeBot", "Bedroom", "/capture");
        assertTrue(text(cams().look("Bedroom", "Board", "")).contains("It's dark there"));
        assertTrue(text(cams().look("EyeBot", "Board", "")).contains("It's dark there"));
        assertFalse(asked.contains("/capture+light"), asked.toString());
    }

    static FaceIndex.Seen seen(String name, int px) {
        return new FaceIndex.Seen(null, name, 1, "in the middle", px, name != null, new double[] { 0, 0, 1, 1 });
    }

    static CameraTool.View view(String cam, boolean own, FaceIndex.Seen... s) {
        return new CameraTool.View(new CameraTool.Camera(cam, "http://x/" + cam, "Office", ""), new byte[0], List.of(s), own, 100, 640);
    }

    @Test
    void theBetterViewOfAFaceWins() {
        var mine = view("mine", true, seen("Sam", 100));
        assertSame(mine, CameraTool.best(List.of(view("other", false, seen("Sam", 120)), mine)), "about as good: its own");
        var closer = view("other", false, seen("Sam", 180));
        assertSame(closer, CameraTool.best(List.of(mine, closer)));
        var blind = view("mine", true);
        assertSame(closer, CameraTool.best(List.of(blind, closer)));
        assertSame(blind, CameraTool.best(List.of(view("other", false), blind)));
    }

    @Test
    void everyoneInTheRoomIsNamedAcrossCameras() {
        assertEquals("", CameraTool.others(List.of(seen("Sam", 90)), List.of(List.of(seen("Sam", 40)))));
        assertEquals(" Also in the room, seen from another side: Ana.",
                CameraTool.others(List.of(seen("Sam", 90)), List.of(List.of(seen("Ana", 40)), List.of(seen("Ana", 30), seen("Sam", 30)))));
        assertTrue(CameraTool.others(List.of(seen("Sam", 90), seen(null, 50)), List.of(List.of(seen("Ana", 40)))).contains("couldn't place"));
        assertEquals(" And someone you don't know, out of this picture.",
                CameraTool.others(List.of(seen("Sam", 90)), List.of(List.of(seen("Sam", 40), seen(null, 40)))));
        assertEquals("", CameraTool.others(List.of(seen("Sam", 90)), List.of(List.of(seen(null, 30)))), "Sam, from a bad angle");
        assertEquals(1, CameraTool.unnamedElsewhere(List.of(seen("Sam", 90)), List.of(List.of(seen("Sam", 40), seen(null, 40)))), "goes to the catalog");
        assertEquals(0, CameraTool.unnamedElsewhere(List.of(seen("Sam", 90)), List.of(List.of(seen(null, 30)))));
    }
}
