package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ToolHubTest {

    @TempDir
    Path dir;

    private static McpServerFeatures.SyncToolSpecification tool(String name, AtomicInteger calls, String text) {
        McpSchema.Tool t = McpSchema.Tool.builder().name(name).description("d")
                .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), false, null, null)).build();
        return McpServerFeatures.SyncToolSpecification.builder().tool(t)
                .callHandler((ex, req) -> {
                    calls.incrementAndGet();
                    return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(text)), false);
                }).build();
    }

    private ToolHub hub(CallStats stats) {
        List<ToolHub.Profile> profiles = List.of(
                new ToolHub.Profile("default", "/sse", "/mcp/message", "/mcp", ToolHub.globs(List.of("*")),
                        ToolHub.globs(List.of("config__*", "secret_tool")), false, null),
                new ToolHub.Profile("voice", "/voice/sse", "/voice/mcp/message", "/voice/mcp",
                        ToolHub.globs(List.of("get_weather", "intent__*")), List.of(), true, null));
        return new ToolHub(profiles, ToolHub.cacheTable(List.of("get_weather=600")), stats,
                new JacksonMcpJsonMapper(new ObjectMapper()), "test", "1");
    }

    private static McpSchema.CallToolRequest req(String name, Map<String, Object> args) {
        return new McpSchema.CallToolRequest(name, args);
    }

    @Test
    void globsAndProfiles() {
        ToolHub.Profile p = new ToolHub.Profile("x", "/s", "/m", "/h", ToolHub.globs(List.of("intent__*", "get_weather")),
                ToolHub.globs(List.of("intent__HassTurnOff")), false, null);
        assertThat(p.allows("intent__HassTurnOn")).isTrue();
        assertThat(p.allows("intent__HassTurnOff")).isFalse();
        assertThat(p.allows("get_weather")).isTrue();
        assertThat(p.allows("get_weathers")).isFalse();
        assertThat(p.allows("web_search")).isFalse();
        assertThat(ToolHub.cacheTable(List.of("a=5", " b = 10 ", "junk"))).containsEntry("a", 5).containsEntry("b", 10).hasSize(2);
    }

    @Test
    void eachEndpointShowsItsOwnTools() {
        ToolHub hub = hub(new CallStats(dir.toString()));
        AtomicInteger n = new AtomicInteger();
        hub.add(tool("get_weather", n, "x"), false);
        hub.add(tool("secret_tool", n, "x"), false);
        hub.add(tool("config__delete_area", n, "x"), true);
        hub.add(tool("intent__HassTurnOn", n, "x"), true);
        assertThat(hub.names("default")).containsExactlyInAnyOrder("get_weather", "intent__HassTurnOn");
        assertThat(hub.names("voice")).containsExactlyInAnyOrder("get_weather", "intent__HassTurnOn");
        assertThat(hub.localNames()).containsExactlyInAnyOrder("get_weather", "secret_tool");
        hub.remove("intent__HassTurnOn");
        assertThat(hub.names("voice")).containsExactly("get_weather");
    }

    @Test
    void cachesSuccessfulResultsAndLogsCalls() {
        CallStats stats = new CallStats(dir.toString());
        ToolHub hub = hub(stats);
        AtomicInteger n = new AtomicInteger();
        var spec = tool("get_weather", n, "Sunny");
        ToolHub.Profile voice = hub.profiles().get(1);
        var wrapped = hub.wrap(voice, spec);
        wrapped.callHandler().apply(null, req("get_weather", Map.of("location", "Paris", "days", 1)));
        wrapped.callHandler().apply(null, req("get_weather", Map.of("days", 1, "location", "Paris")));  // same args, other order
        wrapped.callHandler().apply(null, req("get_weather", Map.of("location", "Rome")));
        assertThat(n.get()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) stats.snapshot().get("tools");
        assertThat(rows.get(0)).containsEntry("tool", "get_weather").containsEntry("calls", 3L).containsEntry("cached", 1L);
        assertThat(dir.resolve("calls.jsonl")).exists();
    }

    @Test
    void speechEndpointsCleanOutput() {
        ToolHub hub = hub(new CallStats(dir.toString()));
        AtomicInteger n = new AtomicInteger();
        var spec = tool("intent__HassTurnOn", n, "┌────┐\n│  Phase:     Full │\n└────┘");
        McpSchema.CallToolResult voice = hub.wrap(hub.profiles().get(1), spec).callHandler().apply(null, req("x", Map.of()));
        McpSchema.CallToolResult raw = hub.wrap(hub.profiles().get(0), spec).callHandler().apply(null, req("x", Map.of()));
        assertThat(((McpSchema.TextContent) voice.content().get(0)).text()).isEqualTo("Phase: Full");
        assertThat(((McpSchema.TextContent) raw.content().get(0)).text()).contains("┌");
    }
}
