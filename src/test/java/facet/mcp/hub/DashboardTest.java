package facet.mcp.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mcp.hub.data-dir=${java.io.tmpdir}/mcp-dashboard-test-${random.uuid}", "mcp.facets.discover=false",
        "mcp.config-dir=${java.io.tmpdir}/mcp-dashboard-test/config", "mcp.downloads=false",
        "mcp.hub.profiles.admin.key-file=${java.io.tmpdir}/mcp-dashboard-test/config/admin-key",
        // nothing of the machine it runs on
        "mcp.rooms.vision-url=", "mcp.homeassistant.url=", "mcp.sync.peers=", "mcp.music.dir=", "mcp.backup.dir=", "mcp.status.services=",
        "mcp.memory.embed-url=http://127.0.0.1:9/v1", "mcp.voiceprint.url=http://127.0.0.1:9"})
class DashboardTest {

    @Autowired TestRestTemplate web;
    @Autowired CallStats stats;
    @Value("${mcp.config-dir}") String config;

    private ResponseEntity<String> ask(HttpMethod how, String path, String key) {
        HttpHeaders h = new HttpHeaders();
        if (key != null) h.setBearerAuth(key);
        return web.exchange(path, how, new HttpEntity<>(h), String.class);
    }

    @Test
    void thePageIsOpenAndItsNumbersNeedTheKey() throws Exception {
        assertTrue(ask(HttpMethod.GET, "/", null).getBody().contains("<title>facet-mcp</title>"));
        assertEquals(200, ask(HttpMethod.GET, "/cards.js", null).getStatusCode().value());
        stats.record("voice", "get_weather", 40, true, false, 10, "{\"city\":\"Springfield\"}");
        for (String path : new String[]{"/dashboard/data", "/stats", "/music/copy", "/dashboard/data?key=wrong"}) {
            var r = ask(HttpMethod.GET, path, null);
            assertEquals(401, r.getStatusCode().value(), path);
            assertFalse(r.getBody().contains("Springfield"));
        }
        assertEquals(401, ask(HttpMethod.POST, "/dashboard/backup", null).getStatusCode().value());

        String key = Files.readString(Path.of(config, "admin-key")).strip();
        assertEquals(200, ask(HttpMethod.GET, "/stats", key).getStatusCode().value());
        assertTrue(ask(HttpMethod.POST, "/dashboard/backup", key).getBody().contains("\"ok\":true"));
        JsonNode d = new ObjectMapper().readTree(ask(HttpMethod.GET, "/dashboard/data", key).getBody());
        assertEquals(1, d.path("tools").get(0).path("errors").asInt());
        assertEquals(1, d.path("backup").path("count").asInt());
        assertEquals(0, d.path("holds").path("people").asInt());
        assertEquals("bad", state(d, "Memory by meaning"), "set up, but not answering");
        assertEquals("off", state(d, "Room memory"));
        assertEquals("off", state(d, "Home Assistant"));
        for (JsonNode h : d.path("health")) if (!"ok".equals(h.path("state").asText())) assertFalse(h.path("fix").asText().isEmpty(), h.toString());
    }

    private static String state(JsonNode d, String name) {
        for (JsonNode h : d.path("health")) if (h.path("name").asText().equals(name)) return h.path("state").asText();
        return "missing";
    }
}
