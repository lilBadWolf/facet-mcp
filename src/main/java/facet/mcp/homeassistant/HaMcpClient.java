package facet.mcp.homeassistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * A small MCP client for one remote server over Streamable HTTP (what Home Assistant's
 * /api/mcp speaks): POST JSON-RPC, read the reply as JSON or as a short SSE body, carry
 * Mcp-Session-Id if the server hands one out, and re-initialize when the session expires.
 */
public class HaMcpClient {

    private static final String PROTOCOL = "2025-03-26";

    private final String url;
    private final Supplier<String> token;
    private final HttpClient http;
    private final Duration timeout;
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong ids = new AtomicLong();
    private String session;
    private boolean initialized;

    public HaMcpClient(String url, Supplier<String> token, HttpClient http, Duration timeout) {
        this.url = url;
        this.token = token;
        this.http = http;
        this.timeout = timeout;
    }

    /** All tools the server offers (follows nextCursor). */
    public synchronized List<JsonNode> listTools() throws IOException, InterruptedException {
        List<JsonNode> tools = new ArrayList<>();
        String cursor = null;
        do {
            ObjectNode params = json.createObjectNode();
            if (cursor != null) params.put("cursor", cursor);
            JsonNode r = request("tools/list", params);
            r.path("tools").forEach(tools::add);
            cursor = r.hasNonNull("nextCursor") ? r.get("nextCursor").asText() : null;
        } while (cursor != null && !cursor.isEmpty());
        return tools;
    }

    /** The raw CallToolResult object (content, isError...). */
    public synchronized JsonNode callTool(String name, JsonNode arguments) throws IOException, InterruptedException {
        ObjectNode params = json.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments == null || arguments.isNull() ? json.createObjectNode() : arguments);
        return request("tools/call", params);
    }

    private JsonNode request(String method, JsonNode params) throws IOException, InterruptedException {
        if (!initialized) initialize();
        try {
            return send(method, params, true);
        } catch (SessionExpired e) {
            initialize();
            return send(method, params, true);
        }
    }

    private void initialize() throws IOException, InterruptedException {
        session = null;
        initialized = false;
        ObjectNode params = json.createObjectNode();
        params.put("protocolVersion", PROTOCOL);
        params.set("capabilities", json.createObjectNode());
        params.set("clientInfo", json.createObjectNode().put("name", "facet-mcp").put("version", "1.0"));
        send("initialize", params, true);
        send("notifications/initialized", null, false);
        initialized = true;
    }

    private JsonNode send(String method, JsonNode params, boolean expectReply) throws IOException, InterruptedException {
        ObjectNode msg = json.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        long id = ids.incrementAndGet();
        if (expectReply) msg.put("id", id);
        if (params != null) msg.set("params", params);

        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(msg.toString()));
        String t = token.get();
        if (t != null && !t.isBlank()) b.header("Authorization", "Bearer " + t.strip());
        if (session != null) b.header("Mcp-Session-Id", session);

        HttpResponse<Stream<String>> r = http.send(b.build(), HttpResponse.BodyHandlers.ofLines());
        try (Stream<String> body = r.body()) {
            int code = r.statusCode();
            if (code == 404 && session != null) throw new SessionExpired();
            if (code == 401 || code == 403) {
                throw new IOException("Home Assistant refused the token (HTTP " + code + ")");
            }
            if (code >= 300) {
                throw new IOException("HTTP " + code + " from " + url + ": " + head(body));
            }
            r.headers().firstValue("Mcp-Session-Id").ifPresent(s -> session = s);
            if (!expectReply) return null;

            String type = r.headers().firstValue("Content-Type").orElse("");
            JsonNode reply = type.contains("text/event-stream") ? fromSse(body.iterator(), id) : fromJson(String.join("\n", (Iterable<String>) body::iterator), id);
            if (reply == null) throw new IOException("No reply to " + method + " from " + url);
            if (reply.has("error")) {
                JsonNode e = reply.get("error");
                throw new IOException(method + " failed: " + e.path("message").asText(e.toString()));
            }
            return reply.path("result");
        }
    }

    /** Reads SSE "data:" events until the reply with our id arrives. */
    JsonNode fromSse(Iterator<String> lines, long id) throws IOException {
        StringBuilder data = new StringBuilder();
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.startsWith("data:")) {
                if (!data.isEmpty()) data.append('\n');
                data.append(line.substring(5).stripLeading());
            } else if (line.isEmpty() && !data.isEmpty()) {
                JsonNode m = match(data.toString(), id);
                data.setLength(0);
                if (m != null) return m;
            }
        }
        return data.isEmpty() ? null : match(data.toString(), id);
    }

    private JsonNode fromJson(String body, long id) throws IOException {
        return match(body, id);
    }

    private JsonNode match(String text, long id) throws IOException {
        JsonNode n = json.readTree(text);
        if (n instanceof ArrayNode a) {
            for (JsonNode m : a) if (m.path("id").asLong(-1) == id) return m;
            return null;
        }
        return n.path("id").asLong(-1) == id ? n : null;
    }

    private static String head(Stream<String> body) {
        String s = String.join(" ", (Iterable<String>) body.limit(5)::iterator);
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private static class SessionExpired extends IOException {
        SessionExpired() { super("session expired"); }
    }
}
