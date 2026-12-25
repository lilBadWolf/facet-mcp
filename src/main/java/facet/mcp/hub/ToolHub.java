package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.WebMvcSseServerTransportProvider;
import io.modelcontextprotocol.server.transport.WebMvcStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * Owns every tool and every MCP endpoint. Each profile is its own MCP server on its own
 * path, showing the tools its include/exclude globs allow. A profile is offered twice, with
 * the same tools: the legacy SSE transport (GET sse, POST message) and Streamable HTTP (one
 * path, plain POSTs with an Mcp-Session-Id header), which small clients like the ESP32 face
 * can speak without holding a stream open. Tools can be added and removed
 * while running (the Home Assistant proxy does), and every call goes through one wrapper
 * that applies the result cache, the call log and, for speech profiles, output cleaning.
 */
public class ToolHub {

    private static final Logger log = LoggerFactory.getLogger(ToolHub.class);
    private static final int CACHE_MAX = 1000;

    public record Profile(String name, String sse, String message, String http, List<Pattern> include,
                          List<Pattern> exclude, boolean speech, String keyFile) {
        public boolean allows(String tool) {
            return include.stream().anyMatch(p -> p.matcher(tool).matches())
                    && exclude.stream().noneMatch(p -> p.matcher(tool).matches());
        }
    }

    private record Served(Profile profile, McpSyncServer server, WebMvcSseServerTransportProvider transport,
                          McpSyncServer httpServer, WebMvcStreamableServerTransportProvider httpTransport,
                          Set<String> names) {}

    private record Cached(long expires, McpSchema.CallToolResult result) {}

    private final Map<String, McpServerFeatures.SyncToolSpecification> specs = new LinkedHashMap<>();
    private final Set<String> remote = new HashSet<>();
    private final List<Served> served = new ArrayList<>();
    private final Map<String, Integer> cacheSeconds;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final CallStats stats;
    private final ObjectMapper canonical = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    public ToolHub(List<Profile> profiles, Map<String, Integer> cacheSeconds, CallStats stats,
                   McpJsonMapper jsonMapper, String name, String version) {
        this.cacheSeconds = Map.copyOf(cacheSeconds);
        this.stats = stats;
        for (Profile p : profiles) {
            WebMvcSseServerTransportProvider transport = WebMvcSseServerTransportProvider.builder()
                    .jsonMapper(jsonMapper)
                    .sseEndpoint(p.sse())
                    .messageEndpoint(p.message())
                    .build();
            McpSyncServer server = McpServer.sync(transport)
                    .serverInfo(name, version)
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(true).logging().build())
                    .build();
            WebMvcStreamableServerTransportProvider http = WebMvcStreamableServerTransportProvider.builder()
                    .jsonMapper(jsonMapper)
                    .mcpEndpoint(p.http())
                    .build();
            McpSyncServer httpServer = McpServer.sync(http)
                    .serverInfo(name, version)
                    .capabilities(McpSchema.ServerCapabilities.builder().tools(true).logging().build())
                    .build();
            served.add(new Served(p, server, transport, httpServer, http, new HashSet<>()));
        }
    }

    /** Turns "get_*" style globs into patterns. */
    public static List<Pattern> globs(Collection<String> globs) {
        List<Pattern> out = new ArrayList<>();
        for (String g : globs) {
            StringBuilder re = new StringBuilder();
            for (String part : g.strip().split("\\*", -1)) {
                if (!re.isEmpty()) re.append(".*");
                re.append(Pattern.quote(part));
            }
            out.add(Pattern.compile(re.toString()));
        }
        return out;
    }

    /** Parses "tool=seconds" entries. */
    public static Map<String, Integer> cacheTable(Collection<String> entries) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String e : entries) {
            int eq = e.indexOf('=');
            if (eq > 0) out.put(e.substring(0, eq).strip(), Integer.parseInt(e.substring(eq + 1).strip()));
        }
        return out;
    }

    public List<Profile> profiles() {
        return served.stream().map(Served::profile).toList();
    }

    /** All routes of all endpoints, for Spring MVC. */
    public RouterFunction<ServerResponse> routes() {
        RouterFunction<ServerResponse> r = null;
        for (Served s : served) {
            r = r == null ? s.transport().getRouterFunction() : r.and(s.transport().getRouterFunction());
            r = r.and(s.httpTransport().getRouterFunction());
        }
        return r;
    }

    /** Adds or replaces a tool on every endpoint whose profile allows it. */
    public synchronized void add(McpServerFeatures.SyncToolSpecification spec, boolean isRemote) {
        String name = spec.tool().name();
        if (specs.containsKey(name)) remove(name);
        specs.put(name, spec);
        if (isRemote) remote.add(name);
        for (Served s : served) {
            if (!s.profile().allows(name)) continue;
            McpServerFeatures.SyncToolSpecification wrapped = wrap(s.profile(), spec);
            s.server().addTool(wrapped);
            s.httpServer().addTool(wrapped);
            s.names().add(name);
        }
    }

    public synchronized void remove(String name) {
        specs.remove(name);
        remote.remove(name);
        cache.keySet().removeIf(k -> k.startsWith(name + "|"));
        for (Served s : served) {
            if (s.names().remove(name)) {
                s.server().removeTool(name);
                s.httpServer().removeTool(name);
            }
        }
    }

    /** Names of tools that live in this server (not proxied). */
    public synchronized Set<String> localNames() {
        Set<String> out = new HashSet<>(specs.keySet());
        out.removeAll(remote);
        return out;
    }

    /** Tool names an endpoint shows. */
    public synchronized Set<String> names(String profile) {
        for (Served s : served) if (s.profile().name().equals(profile)) return Set.copyOf(s.names());
        return Set.of();
    }

    McpServerFeatures.SyncToolSpecification wrap(Profile p, McpServerFeatures.SyncToolSpecification s) {
        String name = s.tool().name();
        BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> inner =
                s.callHandler() != null ? s.callHandler() : (ex, req) -> s.call().apply(ex, req.arguments());
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(s.tool())
                .callHandler((ex, req) -> invoke(p, name, inner, ex, req))
                .build();
    }

    McpSchema.CallToolResult invoke(Profile p, String name,
                                    BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> inner,
                                    McpSyncServerExchange ex, McpSchema.CallToolRequest req) {
        long t0 = System.nanoTime();
        String args = argsJson(req.arguments());
        Integer ttl = cacheSeconds.get(name);
        String key = ttl == null ? null : name + "|" + args;
        McpSchema.CallToolResult r = null;
        boolean hit = false;
        if (key != null) {
            Cached c = cache.get(key);
            if (c != null && c.expires() > System.currentTimeMillis()) {
                r = c.result();
                hit = true;
            }
        }
        try {
            if (r == null) {
                r = inner.apply(ex, req);
                if (key != null && r != null && !Boolean.TRUE.equals(r.isError())) {
                    if (cache.size() >= CACHE_MAX) {
                        long now = System.currentTimeMillis();
                        cache.values().removeIf(c -> c.expires() <= now);
                        if (cache.size() >= CACHE_MAX) cache.clear();
                    }
                    cache.put(key, new Cached(System.currentTimeMillis() + ttl * 1000L, r));
                }
            }
        } catch (RuntimeException e) {
            stats.record(p.name(), name, ms(t0), true, false, 0, args);
            throw e;
        }
        McpSchema.CallToolResult out = p.speech() ? SpeechText.clean(r) : r;
        stats.record(p.name(), name, ms(t0), out != null && Boolean.TRUE.equals(out.isError()), hit, chars(out), args);
        return out;
    }

    private String argsJson(Map<String, Object> args) {
        try {
            return canonical.writeValueAsString(args == null ? Map.of() : args);
        } catch (Exception e) {
            return String.valueOf(args);
        }
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static int chars(McpSchema.CallToolResult r) {
        if (r == null || r.content() == null) return 0;
        int n = 0;
        for (McpSchema.Content c : r.content()) if (c instanceof McpSchema.TextContent t && t.text() != null) n += t.text().length();
        return n;
    }

    public void closeGracefully() {
        for (Served s : served) {
            try {
                s.server().closeGracefully();
                s.httpServer().closeGracefully();
            } catch (Exception e) {
                log.debug("close {}: {}", s.profile().name(), e.getMessage());
            }
        }
    }
}
