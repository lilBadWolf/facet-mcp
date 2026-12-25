package facet.mcp.homeassistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** HaMcpClient against a fake Streamable-HTTP MCP server shaped like Home Assistant's. */
class HomeAssistantProxyTest {

    private final ObjectMapper json = new ObjectMapper();
    private HttpServer fake;
    private String url;
    private final List<String> methods = new CopyOnWriteArrayList<>();
    private final List<String> auth = new CopyOnWriteArrayList<>();
    private final List<String> sessions = new CopyOnWriteArrayList<>();
    private final AtomicInteger sessionNo = new AtomicInteger();
    private volatile boolean expireNext;

    @BeforeEach
    void startFake() throws IOException {
        fake = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fake.createContext("/api/mcp", this::handle);
        fake.start();
        url = "http://127.0.0.1:" + fake.getAddress().getPort() + "/api/mcp";
    }

    @AfterEach
    void stopFake() {
        fake.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        JsonNode msg = json.readTree(ex.getRequestBody());
        String method = msg.path("method").asText();
        methods.add(method);
        auth.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
        String sid = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
        sessions.add(String.valueOf(sid));
        if (!"Bearer good-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            reply(ex, 401, "text/plain", "401: Unauthorized");
            return;
        }
        if (expireNext && sid != null && !method.equals("initialize")) {
            expireNext = false;
            reply(ex, 404, "text/plain", "session not found");
            return;
        }
        long id = msg.path("id").asLong();
        switch (method) {
            case "initialize" -> {
                ex.getResponseHeaders().add("Mcp-Session-Id", "s" + sessionNo.incrementAndGet());
                reply(ex, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{\"tools\":{}},"
                        + "\"serverInfo\":{\"name\":\"home-assistant\",\"version\":\"1\"}}}");
            }
            case "notifications/initialized" -> reply(ex, 202, "text/plain", "");
            case "tools/list" -> reply(ex, 200, "text/event-stream",
                    "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"tools\":["
                            + "{\"name\":\"HassTurnOn\",\"description\":\"Turns on a device\",\"inputSchema\":{\"type\":\"object\","
                            + "\"properties\":{\"name\":{\"type\":\"string\"}}}},"
                            + "{\"name\":\"GetLiveContext\",\"description\":\"Current state of devices\",\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}"
                            + "]}}\n\n");
            case "tools/call" -> reply(ex, 200, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":" + id
                    + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Turned on "
                    + msg.path("params").path("arguments").path("name").asText() + "\"}],\"isError\":false}}");
            default -> reply(ex, 200, "application/json",
                    "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
        }
    }

    private static void reply(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", type);
        ex.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
        ex.close();
    }

    private HaMcpClient client(String token) {
        return new HaMcpClient(url, () -> token, HttpClient.newHttpClient(), Duration.ofSeconds(5));
    }

    @Test
    void listsToolsFromSseReplyWithTokenAndSession() throws Exception {
        List<JsonNode> tools = client("good-token").listTools();
        assertThat(tools).extracting(t -> t.path("name").asText()).containsExactly("HassTurnOn", "GetLiveContext");
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list");
        assertThat(auth).allMatch("Bearer good-token"::equals);
        assertThat(sessions).containsExactly("null", "s1", "s1");
    }

    @Test
    void callsToolAndReusesSession() throws Exception {
        HaMcpClient c = client("good-token");
        c.listTools();
        JsonNode r = c.callTool("HassTurnOn", json.readTree("{\"name\":\"kitchen light\"}"));
        assertThat(r.path("content").get(0).path("text").asText()).isEqualTo("Turned on kitchen light");
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list", "tools/call");
    }

    @Test
    void reinitializesWhenSessionExpires() throws Exception {
        HaMcpClient c = client("good-token");
        c.listTools();
        expireNext = true;
        assertThat(c.listTools()).hasSize(2);
        assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list",
                "tools/list", "initialize", "notifications/initialized", "tools/list");
        assertThat(sessions.get(sessions.size() - 1)).isEqualTo("s2");
    }

    @Test
    void badTokenIsReportedClearly() {
        assertThatThrownBy(() -> client("wrong").listTools())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("refused the token (HTTP 401)");
    }

    @Test
    void namesClashGetPrefixed() {
        assertThat(HomeAssistantProxy.localName("HassTurnOn", Set.of("get_weather"))).isEqualTo("HassTurnOn");
        assertThat(HomeAssistantProxy.localName("get_weather", Set.of("get_weather"))).isEqualTo("ha_get_weather");
    }

    @Test
    void specLabelsDescriptionAndKeepsSchema() throws Exception {
        HomeAssistantProxy p = new HomeAssistantProxy(null, url, "/nonexistent", 5);
        JsonNode remote = client("good-token").listTools().get(0);
        var spec = p.spec("HassTurnOn", "HassTurnOn", remote);
        assertThat(spec.tool().name()).isEqualTo("HassTurnOn");
        assertThat(spec.tool().description()).isEqualTo("Home Assistant: Turns on a device");
        assertThat(spec.tool().inputSchema().properties()).containsKey("name");
    }

    @Test
    void convertsResultsIncludingErrors() throws Exception {
        HomeAssistantProxy p = new HomeAssistantProxy(null, url, "/nonexistent", 5);
        McpSchema.CallToolResult ok = p.toResult(json.readTree(
                "{\"content\":[{\"type\":\"text\",\"text\":\"Done\"}],\"isError\":false}"));
        assertThat(((McpSchema.TextContent) ok.content().get(0)).text()).isEqualTo("Done");
        assertThat(ok.isError()).isFalse();
        McpSchema.CallToolResult bad = p.toResult(json.readTree(
                "{\"content\":[{\"type\":\"text\",\"text\":\"No device\"}],\"isError\":true}"));
        assertThat(bad.isError()).isTrue();
    }
}
