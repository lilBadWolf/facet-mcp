package facet.mcp.hub;

import facet.mcp.tools.CameraTool;
import facet.mcp.tools.EyeBotTool;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the ToolHub (replacing Spring AI's single auto-configured server; see
 * spring.ai.mcp.server.enabled=false), exposes its endpoints, and guards keyed endpoints.
 */
@Configuration
public class ToolHubConfig {

    private static final Logger log = LoggerFactory.getLogger(ToolHubConfig.class);

    @Bean(destroyMethod = "closeGracefully")
    public ToolHub toolHub(HubProperties props, List<ToolCallbackProvider> providers, CameraTool cameraTool, EyeBotTool eyebotTool, CallStats stats) {
        List<ToolHub.Profile> profiles = props.getProfiles().entrySet().stream()
                .map(e -> new ToolHub.Profile(e.getKey(), e.getValue().getSse(), e.getValue().getMessage(),
                        httpPath(e.getValue()),
                        ToolHub.globs(e.getValue().getInclude()), ToolHub.globs(e.getValue().getExclude()),
                        e.getValue().isSpeech(), e.getValue().getKeyFile()))
                .toList();
        if (profiles.isEmpty()) {
            profiles = List.of(new ToolHub.Profile("default", "/sse", "/mcp/message", "/mcp",
                    ToolHub.globs(List.of("*")), List.of(), false, null));
        }
        String version = getClass().getPackage().getImplementationVersion();     // from pom.xml; none when run from an IDE
        ObjectMapper om = new ObjectMapper()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .setSerializationInclusion(JsonInclude.Include.NON_NULL);
        ToolHub hub = new ToolHub(profiles, ToolHub.cacheTable(props.getCache()), stats,
                new JacksonMcpJsonMapper(om), "facet-mcp", version == null ? "dev" : version);
        for (ToolCallbackProvider provider : providers) {
            for (ToolCallback cb : provider.getToolCallbacks()) hub.add(McpToolUtils.toSyncToolSpecification(cb), false);
        }
        hub.add(CameraTool.lookSpec(cameraTool), false);   // answers with a picture
        hub.add(EyeBotTool.useSpec(eyebotTool), false);    // answers with the Facet's new setting
        for (ToolHub.Profile p : hub.profiles()) {
            log.info("MCP endpoint {} at {} and {}: {} tools{}{}", p.name(), p.sse(), p.http(), hub.names(p.name()).size(),
                    p.speech() ? ", speech output" : "", p.keyFile() != null ? ", key required" : "");
        }
        return hub;
    }

    /** The profile's Streamable HTTP path: as set, else its SSE path with a final /sse made /mcp. */
    static String httpPath(HubProperties.ProfileProps p) {
        if (p.getHttp() != null && !p.getHttp().isBlank()) return p.getHttp();
        String sse = p.getSse() == null ? "/sse" : p.getSse();
        return sse.endsWith("/sse") ? sse.substring(0, sse.length() - 4) + "/mcp" : sse + "/mcp";
    }

    @Bean
    public RouterFunction<ServerResponse> mcpRoutes(ToolHub hub) {
        return hub.routes();
    }

    /**
     * Keyed endpoints check the key on their SSE request. The message endpoint needs no
     * separate check: it only accepts session ids handed out on that endpoint's SSE stream.
     * The Streamable HTTP path has no such handshake, so every request to it is checked.
     */
    @Bean
    public FilterRegistrationBean<Filter> endpointKeyFilter(ToolHub hub) {
        Map<String, byte[]> keys = new HashMap<>();
        for (ToolHub.Profile p : hub.profiles()) {
            if (p.keyFile() == null || p.keyFile().isBlank()) continue;
            byte[] key = loadOrCreateKey(Path.of(p.keyFile())).getBytes(StandardCharsets.UTF_8);
            keys.put(p.sse(), key);
            keys.put(p.http(), key);
        }
        Filter filter = (req, res, chain) -> {
            HttpServletRequest r = (HttpServletRequest) req;
            byte[] want = keys.get(r.getRequestURI());
            if (want != null && !"OPTIONS".equals(r.getMethod())) {
                String got = r.getParameter("key");
                String auth = r.getHeader("Authorization");
                if (auth != null && auth.startsWith("Bearer ")) got = auth.substring(7).strip();
                if (got == null || !MessageDigest.isEqual(want, got.getBytes(StandardCharsets.UTF_8))) {
                    ((HttpServletResponse) res).sendError(401, "This MCP endpoint needs its key");
                    return;
                }
            }
            chain.doFilter(req, res);
        };
        FilterRegistrationBean<Filter> bean = new FilterRegistrationBean<>(filter);
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);   // after CORS, so 401s still carry CORS headers
        return bean;
    }

    static String loadOrCreateKey(Path file) {
        try {
            if (Files.exists(file)) return Files.readString(file).strip();
            Files.createDirectories(file.getParent());
            byte[] b = new byte[32];
            new SecureRandom().nextBytes(b);
            String key = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
            Files.writeString(file, key + "\n");
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // not a POSIX file system
            }
            log.info("Created endpoint key {}", file);
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("Can't read or create key file " + file + ": " + e.getMessage(), e);
        }
    }
}
