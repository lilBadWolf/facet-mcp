package facet.mcp.homeassistant;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import facet.mcp.hub.ToolHub;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Re-exports a remote MCP server's tools (Home Assistant) through this server, so clients on
 * the network need only one MCP endpoint. Tools keep their names (prefixed "ha_" only if one
 * would clash with a local tool), calls are forwarded as-is, and the list is refreshed
 * periodically so tools added or removed in Home Assistant appear without a restart.
 * Where Home Assistant is and its token come from Integrations (the app's Settings → Integrations,
 * else mcp.homeassistant.url and its token file); off while it has no address, and reconnected
 * when they change.
 */
@Component
public class HomeAssistantProxy {

    private static final Logger log = LoggerFactory.getLogger(HomeAssistantProxy.class);
    static final String PREFIX = "ha_";
    static final String LABEL = "Home Assistant: ";

    private final ToolHub hub;
    private final Integrations integrations;
    private final long refreshMinutes;
    private final ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** Our tool name → [remote name, tool JSON as last registered]. */
    private final Map<String, String[]> exposed = new ConcurrentHashMap<>();
    private ScheduledExecutorService timer;
    private volatile HaMcpClient client;
    private String lastError = "";

    @org.springframework.beans.factory.annotation.Autowired
    public HomeAssistantProxy(ToolHub hub, Integrations integrations,
                              @Value("${mcp.homeassistant.refresh-minutes:5}") long refreshMinutes) {
        this.hub = hub;
        this.integrations = integrations;
        this.refreshMinutes = Math.max(1, refreshMinutes);
    }

    /** Tests: a fixed address and token file. */
    HomeAssistantProxy(ToolHub hub, String url, String tokenFile, long refreshMinutes) {
        this(hub, new Integrations(null, url, tokenFile), refreshMinutes);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        integrations.onChange(this::connect);
        connect();
    }

    /** (Re)connects to wherever Integrations says Home Assistant is; drops its tools when it's gone. */
    synchronized void connect() {
        String url = integrations.haMcpUrl();
        if (url.isEmpty()) {
            client = null;
            if (hub != null) for (String name : Set.copyOf(exposed.keySet())) hub.remove(name);
            exposed.clear();
            log.info("Home Assistant proxy off (no Home Assistant address)");
            return;
        }
        client = new HaMcpClient(url, integrations::haToken,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build(), Duration.ofSeconds(30));
        lastError = "";
        if (timer == null) {
            timer = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ha-proxy");
                t.setDaemon(true);
                return t;
            });
            timer.scheduleWithFixedDelay(this::sync, 0, refreshMinutes, TimeUnit.MINUTES);
        } else {
            timer.execute(this::sync);
        }
    }

    @PreDestroy
    public void stop() {
        if (timer != null) timer.shutdownNow();
    }

    /** Lists the remote tools and brings our registrations in line with them. */
    void sync() {
        HaMcpClient client = this.client;
        if (hub == null || client == null) return;
        try {
            if (integrations.haToken().isEmpty()) throw new IOException("no Home Assistant token");
            List<JsonNode> remote = client.listTools();
            Set<String> local = hub.localNames();

            Set<String> seen = new HashSet<>();
            int added = 0, changed = 0;
            for (JsonNode tool : remote) {
                String remoteName = tool.path("name").asText();
                if (remoteName.isEmpty()) continue;
                String name = localName(remoteName, local);
                seen.add(name);
                String key = tool.toString();
                String[] prev = exposed.get(name);
                if (prev != null && prev[1].equals(key)) continue;
                if (prev != null) {
                    hub.remove(name);
                    changed++;
                } else {
                    added++;
                }
                hub.add(spec(name, remoteName, tool), true);
                exposed.put(name, new String[]{remoteName, key});
            }
            int removed = 0;
            for (String name : Set.copyOf(exposed.keySet())) {
                if (!seen.contains(name)) {
                    hub.remove(name);
                    exposed.remove(name);
                    removed++;
                }
            }
            if (added + changed + removed > 0 || !lastError.isEmpty()) {
                log.info("Home Assistant tools: {} offered ({} added, {} changed, {} removed)",
                        exposed.size(), added, changed, removed);
            }
            lastError = "";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (!msg.equals(lastError)) log.warn("Home Assistant proxy: {} (keeping {} tools)", msg, exposed.size());
            lastError = msg;
        }
    }

    /** Remote name as-is, unless a local tool already uses it. */
    static String localName(String remoteName, Set<String> localNames) {
        return localNames.contains(remoteName) ? PREFIX + remoteName : remoteName;
    }

    McpServerFeatures.SyncToolSpecification spec(String name, String remoteName, JsonNode remote) {
        ObjectNode t = remote.deepCopy();
        t.put("name", name);
        String desc = t.path("description").asText("");
        t.put("description", desc.startsWith(LABEL) ? desc : LABEL + desc);
        if (!t.has("inputSchema")) t.set("inputSchema", json.createObjectNode().put("type", "object"));
        McpSchema.Tool tool = json.convertValue(t, McpSchema.Tool.class);
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, req) -> call(remoteName, req.arguments()))
                .build();
    }

    McpSchema.CallToolResult call(String remoteName, Map<String, Object> args) {
        HaMcpClient client = this.client;
        if (client == null) return new McpSchema.CallToolResult(
                List.of(new McpSchema.TextContent("Home Assistant isn't connected.")), true);
        try {
            JsonNode r = client.callTool(remoteName, json.valueToTree(args == null ? Map.of() : args));
            return toResult(r);
        } catch (Exception e) {
            log.warn("Home Assistant {} failed: {}", remoteName, e.getMessage());
            return new McpSchema.CallToolResult(
                    List.of(new McpSchema.TextContent("Home Assistant call failed: " + e.getMessage())), true);
        }
    }

    McpSchema.CallToolResult toResult(JsonNode r) {
        try {
            return json.convertValue(r, McpSchema.CallToolResult.class);
        } catch (IllegalArgumentException e) {
            // Content we can't map (a newer content type?): pass its text on rather than fail.
            return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(r.toString())),
                    r.path("isError").asBoolean(false));
        }
    }
}
