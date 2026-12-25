package facet.mcp.hub;

import facet.mcp.homeassistant.Integrations;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The app's Settings → Integrations, over plain HTTP:
 *   GET  /integrations                          what's connected (never the token)
 *   POST /integrations/homeassistant            {"url", "token"}: connect, test; "url": "" disconnects
 *   GET  /integrations/homeassistant/cameras    every Home Assistant camera, and which are picked
 *   POST /integrations/homeassistant/cameras    {"entity", "on", "name", "room"}: pick one or not
 *   GET  /integrations/homeassistant/sensors    its motion/occupancy sensors, and which are picked
 *   POST /integrations/homeassistant/sensors    {"entity", "on", "room"}: movement there = someone in that room
 * All but the first need the admin endpoint's key (Authorization: Bearer <key>), when the server
 * has one: they hand out a token and choose what the personas can see.
 */
@RestController
public class IntegrationsController {

    private final Integrations integrations;
    private final byte[] adminKey;            // null: this server has no keyed endpoint

    public IntegrationsController(Integrations integrations, ToolHub hub) {
        this.integrations = integrations;
        ToolHub.Profile keyed = hub.profiles().stream().filter(p -> p.keyFile() != null && !p.keyFile().isBlank())
                .sorted((a, b) -> Boolean.compare(!"admin".equals(a.name()), !"admin".equals(b.name()))).findFirst().orElse(null);
        this.adminKey = keyed == null ? null
                : ToolHubConfig.loadOrCreateKey(Path.of(keyed.keyFile())).getBytes(StandardCharsets.UTF_8);
    }

    boolean admin(HttpServletRequest r) {
        if (adminKey == null) return true;
        String auth = r.getHeader("Authorization");
        String got = auth != null && auth.startsWith("Bearer ") ? auth.substring(7).strip() : null;
        return got != null && MessageDigest.isEqual(adminKey, got.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Map<String, Object>> refused() {
        return ResponseEntity.status(401).body(Map.of("said", "That needs the tool server's admin key."));
    }

    @GetMapping("/integrations")
    public Map<String, Object> status(HttpServletRequest r) {
        Map<String, Object> ha = new LinkedHashMap<>();
        ha.put("url", integrations.haBase());
        ha.put("token", !integrations.haToken().isEmpty());
        ha.put("from", integrations.haFrom());
        ha.put("cameras", integrations.haCameras().size());
        return Map.of("homeassistant", ha, "keyed", adminKey != null, "admin", admin(r));
    }

    @PostMapping("/integrations/homeassistant")
    public ResponseEntity<Map<String, Object>> connect(@RequestBody Map<String, String> body, HttpServletRequest r) {
        if (!admin(r)) return refused();
        String said = integrations.setHa(body.getOrDefault("url", ""), body.get("token"));
        return ResponseEntity.ok(Map.of("said", said, "ok", said.startsWith("Connected") || said.endsWith("disconnected.")));
    }

    @GetMapping("/integrations/homeassistant/cameras")
    public ResponseEntity<Map<String, Object>> cameras(HttpServletRequest r) {
        if (!admin(r)) return refused();
        try {
            return ResponseEntity.ok(Map.of("cameras", integrations.haAllCameras()));
        } catch (Exception e) {
            return ResponseEntity.ok(Map.of("cameras", java.util.List.of(),
                    "said", "Couldn't list Home Assistant's cameras (" + e.getMessage() + ")."));
        }
    }

    @PostMapping("/integrations/homeassistant/cameras")
    public ResponseEntity<Map<String, Object>> pick(@RequestBody Map<String, Object> body, HttpServletRequest r) {
        if (!admin(r)) return refused();
        String said = integrations.setHaCamera(String.valueOf(body.get("entity")), Boolean.TRUE.equals(body.get("on")),
                body.get("name") instanceof String n ? n : null, body.get("room") instanceof String rm ? rm : null);
        return ResponseEntity.ok(Map.of("said", said));
    }

    @GetMapping("/integrations/homeassistant/sensors")
    public ResponseEntity<Map<String, Object>> sensors(HttpServletRequest r) {
        if (!admin(r)) return refused();
        try {
            return ResponseEntity.ok(Map.of("sensors", integrations.haAllSensors()));
        } catch (Exception e) {
            return ResponseEntity.ok(Map.of("sensors", java.util.List.of(),
                    "said", "Couldn't list Home Assistant's sensors (" + e.getMessage() + ")."));
        }
    }

    @PostMapping("/integrations/homeassistant/sensors")
    public ResponseEntity<Map<String, Object>> pickSensor(@RequestBody Map<String, Object> body, HttpServletRequest r) {
        if (!admin(r)) return refused();
        String said = integrations.setHaSensor(String.valueOf(body.get("entity")), Boolean.TRUE.equals(body.get("on")),
                body.get("name") instanceof String n ? n : null, body.get("room") instanceof String rm ? rm : null);
        return ResponseEntity.ok(Map.of("said", said));
    }
}
