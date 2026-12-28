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

    private JsonNode send(HttpMethod how, String path, String body) throws Exception {
        HttpHeaders h = new HttpHeaders();
        h.setBearerAuth(Files.readString(Path.of(config, "admin-key")).strip());
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        return new ObjectMapper().readTree(web.exchange(path, how, new HttpEntity<>(body, h), String.class).getBody());
    }

    @Test
    void whatItKeepsNeedsTheKeyAndCanBeChanged() throws Exception {
        assertEquals(200, ask(HttpMethod.GET, "/kept.js", null).getStatusCode().value());
        for (String path : new String[]{"/dashboard/memories", "/dashboard/notes", "/dashboard/reminders"}) {
            assertEquals(401, ask(HttpMethod.GET, path, null).getStatusCode().value(), path);
            assertEquals(401, ask(HttpMethod.POST, path, null).getStatusCode().value(), path);
        }
        assertEquals(401, ask(HttpMethod.DELETE, "/dashboard/notes?id=x", null).getStatusCode().value());

        // a memory about nobody in particular, one about somebody, and a character's own apart from them
        assertTrue(send(HttpMethod.POST, "/dashboard/memories", "{\"text\":\"The spare key is in the shed\"}").path("ok").asBoolean());
        assertTrue(send(HttpMethod.POST, "/dashboard/memories", "{\"text\":\"Robin loves horses\",\"about\":\"Robin\"}").path("ok").asBoolean());
        assertFalse(send(HttpMethod.POST, "/dashboard/memories", "{\"text\":\" \"}").path("ok").asBoolean());
        send(HttpMethod.POST, "/memories", "{\"text\":\"I beat them at chess\",\"persona\":\"house\"}");
        JsonNode m = send(HttpMethod.GET, "/dashboard/memories", null);
        assertEquals(2, m.path("shared").size());
        assertEquals("Robin", m.path("shared").get(0).path("about").asText());
        assertEquals(1, m.path("own").path("house").size());

        // a note: made, renamed in place, not over a newer one, never by a close match
        JsonNode n = send(HttpMethod.POST, "/dashboard/notes", "{\"title\":\"Packing list\",\"text\":\"socks\"}").path("note");
        assertFalse(send(HttpMethod.POST, "/dashboard/notes", "{\"title\":\"packing LIST\",\"text\":\"other\"}").path("ok").asBoolean());
        JsonNode r = send(HttpMethod.POST, "/dashboard/notes", "{\"id\":\"packing-list\",\"title\":\"Trip\",\"text\":\"socks\\nhat\",\"seen\":" + n.path("modified") + "}");
        assertTrue(r.path("ok").asBoolean(), r.toString());
        JsonNode late = send(HttpMethod.POST, "/dashboard/notes", "{\"id\":\"packing-list\",\"title\":\"Trip\",\"text\":\"lost\",\"seen\":1}");
        assertFalse(late.path("ok").asBoolean());
        assertEquals("socks\nhat", late.path("note").path("text").asText());
        assertFalse(send(HttpMethod.DELETE, "/dashboard/notes?id=packing", null).path("ok").asBoolean());
        assertFalse(send(HttpMethod.DELETE, "/dashboard/notes?id=../admin-key", null).path("ok").asBoolean());
        assertEquals(1, send(HttpMethod.GET, "/dashboard/notes", null).size());
        assertTrue(send(HttpMethod.DELETE, "/dashboard/notes?id=packing-list", null).path("ok").asBoolean());

        // a reminder: the words changed and the time kept, then cancelled
        assertTrue(send(HttpMethod.POST, "/dashboard/reminders", "{\"text\":\"bread\",\"when\":\"2099-01-01T08:00:00.000Z\",\"where\":\"Kitchen\"}").path("ok").asBoolean());
        JsonNode one = send(HttpMethod.GET, "/dashboard/reminders", null).get(0);
        assertEquals(java.time.Instant.parse("2099-01-01T08:00:00Z").toEpochMilli(), one.path("due").asLong());
        assertFalse(send(HttpMethod.POST, "/dashboard/reminders", "{\"id\":1,\"text\":\"x\",\"was\":\"not that\"}").path("ok").asBoolean());
        assertTrue(send(HttpMethod.POST, "/dashboard/reminders", "{\"id\":1,\"text\":\"the bread\",\"was\":\"bread\",\"where\":\"\"}").path("ok").asBoolean());
        JsonNode two = send(HttpMethod.GET, "/dashboard/reminders", null).get(0);
        assertEquals("the bread", two.path("text").asText());
        assertEquals(one.path("due"), two.path("due"));
        assertTrue(two.path("where").isNull());
        assertFalse(send(HttpMethod.POST, "/dashboard/reminders", "{\"text\":\"late\",\"when\":\"2001-01-01 08:00\"}").path("ok").asBoolean());
        assertTrue(send(HttpMethod.DELETE, "/dashboard/reminders/1", null).path("ok").asBoolean());
        assertEquals(0, send(HttpMethod.GET, "/dashboard/reminders", null).size());
    }

    private static String state(JsonNode d, String name) {
        for (JsonNode h : d.path("health")) if (h.path("name").asText().equals(name)) return h.path("state").asText();
        return "missing";
    }
}
