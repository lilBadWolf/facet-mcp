package facet.mcp.hub;

import facet.mcp.tools.LidarMap;
import facet.mcp.tools.RoomMemory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Which cameras remember what their room looks like (RoomMemory), for the app's Integrations page:
 *   GET  /rooms        every camera: {camera, room, on, here}, and for one that's on {at, summary, things, note}
 *   POST /rooms        {"camera", "on"}: switch one on or off (off forgets what it saw)
 *   POST /rooms/look   {"camera"}: look now
 *   GET  /rooms/map    the lidars' maps: {device: {room, at, mm[360], walls, things}}
 * All need the admin key (PeopleGuard).
 */
@RestController
public class RoomController {

    private final RoomMemory rooms;
    private final LidarMap lidar;

    public RoomController(RoomMemory rooms, LidarMap lidar) { this.rooms = rooms; this.lidar = lidar; }

    @GetMapping("/rooms")
    public List<Map<String, Object>> list() { return rooms.list(); }

    @GetMapping("/rooms/map")
    public com.fasterxml.jackson.databind.JsonNode map() { return lidar.maps(); }

    @PostMapping("/rooms")
    public Map<String, Object> set(@RequestBody Map<String, Object> body) {
        if (!(body.get("on") instanceof Boolean on)) return Map.of("said", "on is true or false.");
        return Map.of("said", rooms.set(body.get("camera") instanceof String s ? s : "", on));
    }

    @PostMapping("/rooms/look")
    public Map<String, Object> look(@RequestBody Map<String, Object> body) {
        return Map.of("said", rooms.lookNow(body.get("camera") instanceof String s ? s : ""));
    }
}
