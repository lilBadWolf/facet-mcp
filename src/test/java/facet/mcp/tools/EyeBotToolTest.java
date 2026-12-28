package facet.mcp.tools;

import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EyeBotToolTest {

    private HttpServer server;
    private final List<String> got = new ArrayList<>();
    private FacetNetwork net;
    private EyeBotTool tool;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            String path = x.getRequestURI().getPath(), body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            got.add(path + " " + body);
            boolean none = body.contains("Nobody");
            byte[] out = (path.equals("/api/info") ? "{\"host\":\"ed-e-eyebot\"}" : none ? "{\"error\":\"nothing like that in the music\"}"
                    : path.equals("/api/music") ? "{\"on\":true,\"title\":\"Blue Moon\",\"artist\":\"The Band\"}" : "{\"ok\":true}").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(none ? 409 : 200, out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        server.start();
        net = new FacetNetwork(false);
        add("ED-E", "Office", "camera", "speaker", "mic");
        add("EyeBot 8008", "Kitchen", "camera");
        tool = new EyeBotTool(net);
    }

    private void add(String name, String room, String... caps) {
        net.add(new FacetNetwork.Device(name, "127.0.0.1", server.getAddress().getPort(), "camera", room, "", "", List.of(caps), "", ""));
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void onlyOnesWithASpeakerByNameOrRoom() {
        assertEquals("ED-E", tool.pick("").name());
        assertEquals("ED-E", tool.pick("Eddie").name());
        assertEquals("ED-E", tool.pick("the office").name());
        assertEquals(null, tool.pick("Kitchen"));
        add("Rex", "Hall", "speaker");
        assertEquals(null, tool.pick(""), "two of them: it asks which");
        assertTrue(tool.say("Hi", "").startsWith("Which one?"));
        assertTrue(tool.say("Hi", "Kitchen").contains("ED-E in the Office"));
    }

    @Test
    void announcesAndPlays() {
        assertEquals("Done: ED-E in the Office is announcing it now.", tool.say("Dinner's ready", null));
        assertEquals("/api/say {\"text\":\"Dinner's ready\"}", got.get(0));
        assertEquals("Done: playing on ED-E in the Office: Blue Moon by The Band.", tool.music("play", "The Band", null));
        assertEquals("Done: the music on ED-E is off.", tool.music("stop", null, "ED-E"));
        assertEquals("That didn't work on ED-E: nothing like that in the music", tool.music("play", "Nobody", null));
    }

    private static String choice(McpSchema.CallToolResult r) {
        return ((McpSchema.TextResourceContents) ((McpSchema.EmbeddedResource) r.content().get(1)).resource()).text();
    }

    @Test
    void aFacetGetsItsChoice() {
        McpSchema.CallToolResult r = tool.use("office", null, null, false, "Desk");
        assertEquals("{\"name\":\"ED-E\",\"url\":\"http://ed-e-eyebot.local\",\"listen\":true,\"speak\":\"heard\"}", choice(r));
        assertTrue(choice(tool.use("", null, "always", false, "Desk")).contains("\"listen\":false,\"speak\":\"always\""));
        assertEquals("null", choice(tool.use("", null, null, true, "Desk")));
        assertTrue(tool.use("", true, null, false, "").isError(), "nobody else can");
        assertFalse(tool.use("Attic", true, null, false, "Desk").isError());
        assertEquals(1, tool.use("Attic", true, null, false, "Desk").content().size());
    }
}
