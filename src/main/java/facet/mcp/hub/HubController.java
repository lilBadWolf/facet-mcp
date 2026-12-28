package facet.mcp.hub;

import facet.mcp.tools.AppLink;
import facet.mcp.tools.FacetNetwork;
import facet.mcp.tools.PeopleBoard;
import facet.mcp.tools.FacetTool;
import facet.mcp.tools.ReminderTool;
import facet.mcp.tools.RoomWatch;
import facet.mcp.tools.SensorsTool;
import facet.mcp.tools.TownIndex;
import org.springframework.web.bind.annotation.GetMapping;
import java.util.concurrent.CompletableFuture;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Plain HTTP next to MCP: /stats (what the bots call, how fast, how often it fails; needs the admin key) and
 * /reminders/claim, which Facet polls to speak reminders that have come due, and /facets/hello,
 * where a Facet checks in so messages kept for its persona reach it at once, /facets/claim (the
 * same, and the messages for the app and browsers, and who else is on) and /facets/announce.
 */
@RestController
public class HubController {

    private final CallStats stats;
    private final ReminderTool reminders;
    private final FacetNetwork facets;
    private final FacetTool facetTool;
    private final AppLink link;
    private final PeopleBoard people;

    private final RoomWatch rooms;
    private final SensorsTool sensors;
    private final TownIndex towns;
    private final facet.mcp.tools.Near near;

    public HubController(CallStats stats, ReminderTool reminders, FacetNetwork facets, FacetTool facetTool, AppLink link, PeopleBoard people,
                         RoomWatch rooms, SensorsTool sensors, TownIndex towns, facet.mcp.tools.Near near) {
        this.near = near;
        this.rooms = rooms;
        this.sensors = sensors;
        this.towns = towns;
        this.stats = stats;
        this.reminders = reminders;
        this.facets = facets;
        this.facetTool = facetTool;
        this.link = link;
        this.people = people;
    }

    /**
     * The Facets on now (boards and the app), then the cameras and sensors, for a device's settings
     * to pick what it belongs to: name, kind, room, persona (a Facet's), board, facet (whom a camera
     * or sensor belongs to), and for those caps (what it can do) and url.
     */
    @GetMapping("/facets")
    public List<Map<String, Object>> facetList() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (FacetNetwork.Device d : facets.faces())
            out.add(Map.of("name", d.name(), "kind", "face", "room", d.room(),
                    "persona", d.personaName().isEmpty() ? d.persona() : d.personaName(), "board", !d.pull()));
        for (FacetNetwork.Device d : facets.devices())
            if (!d.face()) out.add(Map.of("name", d.name(), "kind", d.kind(), "room", d.room(), "persona", "", "board", true,
                    "facet", facets.ownerOf(d.name()), "caps", d.caps(), "url", d.base()));
        return out;
    }

    /**
     * Every sensor device's readings now, for dashboards (piFacet's Sensors tab): name, room, kind,
     * facet (whom it belongs to), caps, and radar / distance / climate / location as each answers
     * them. Coordinates are left out.
     */
    @GetMapping("/sensors")
    public List<Map<String, Object>> sensorList() {
        return sensors.readings(facets::ownerOf);
    }

    /**
     * Where the house is, from a device with a GPS ("location" in its caps, e.g. piFacet's):
     * {"place": "Town, ST", "from": its name}, or {} when none knows. Facets use it before guessing
     * from the internet address.
     */
    @GetMapping("/place")
    public Map<String, Object> place() {
        for (FacetNetwork.Device d : facets.devices()) {
            if (!d.caps().contains("location")) continue;
            try {
                java.net.http.HttpResponse<String> r = PLACE_HTTP.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(d.base() + "/api/location")).timeout(java.time.Duration.ofSeconds(4)).GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                String place = new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.body()).path("place").asText("");
                if (r.statusCode() == 200 && !place.isBlank()) return Map.of("place", place, "from", d.name());
            } catch (Exception ignored) { }
        }
        return Map.of();
    }

    /**
     * The town at a spot, for devices that can't look it up themselves (a SenseBot's GPS):
     * {"place": "Town, ST"} or {}. Offline first, from the GeoNames list (TownIndex); without that
     * list, OpenStreetMap's Nominatim, sent rounded to two decimals (about a kilometre), each spot
     * asked once.
     */
    @GetMapping("/town")
    public Map<String, Object> town(@RequestParam double lat, @RequestParam double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180) return Map.of();
        String offline = towns.near(lat, lon);
        if (offline != null) return offline.isEmpty() ? Map.of() : Map.of("place", offline);
        String key = String.format(java.util.Locale.ROOT, "%.2f,%.2f", lat, lon);
        String known = TOWNS.get(key);
        if (known != null) return known.isEmpty() ? Map.of() : Map.of("place", known);
        String[] ll = key.split(",");
        try {
            java.net.http.HttpResponse<String> r = TOWN_HTTP.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                    "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=10&addressdetails=1&lat=" + ll[0] + "&lon=" + ll[1]))
                    .header("User-Agent", "Facet/1.0").timeout(java.time.Duration.ofSeconds(15)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) return Map.of();
            String place = townOf(new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.body()).path("address"));
            TOWNS.put(key, place);
            return place.isEmpty() ? Map.of() : Map.of("place", place);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** "Town, ST" in the US, else "Town, Region", from a Nominatim address. */
    static String townOf(com.fasterxml.jackson.databind.JsonNode a) {
        String town = "";
        for (String k : new String[]{"city", "town", "village", "hamlet", "municipality", "county"})
            if (town.isEmpty()) town = a.path(k).asText("");
        String region = "us".equals(a.path("country_code").asText(""))
                ? a.path("ISO3166-2-lvl4").asText("").replaceAll(".*-", "")
                : a.path("state").asText(a.path("country").asText(""));
        if (town.isEmpty()) return "";
        return region.isEmpty() ? town : town + ", " + region;
    }

    private static final java.util.Map<String, String> TOWNS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.net.http.HttpClient TOWN_HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5)).build();

    private static final java.net.http.HttpClient PLACE_HTTP = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1).connectTimeout(java.time.Duration.ofSeconds(2)).build();

    /** The app's waiting request (see AppLink): {nudge: true}, {look: id}, or {} after 25 s. */
    @GetMapping("/facets/wait")
    public CompletableFuture<Map<String, Object>> await(@RequestParam(defaultValue = "facet") String client) {
        return link.await(client);
    }

    /** The app's answer to a look: the JPEG. */
    @PostMapping(value = "/facets/picture", consumes = {"image/jpeg", "application/octet-stream"})
    public Map<String, Object> picture(@RequestParam String id, @RequestBody byte[] jpeg) {
        return Map.of("ok", jpeg.length <= 6 * 1024 * 1024 && link.picture(id, jpeg));
    }

    /**
     * A Facet's always-on camera: someone came into its room, is still there, or it's empty.
     * {"event": "arrived"|"here"|"empty", "names": ["Alex"], "strangers": 0}; "look": true has the
     * server look through the camera of that name to see who arrived (EyeBots); "sensor": true is a
     * sensor with no camera of its own (a SenseBot's radar): an arrival looks through a camera in
     * that room. See RoomWatch.
     */
    @PostMapping("/presence")
    public Map<String, Object> presence(@RequestParam(defaultValue = "facet") String client, @RequestParam(required = false) String room,
                                        @RequestBody Map<String, Object> body) {
        Object n = body.get("names");
        List<String> names = n instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
        int strangers = body.get("strangers") instanceof Number x ? x.intValue() : 0;
        // A camera that only noticed movement (an EyeBot) asks the server to look through it for who.
        // A sensor that belongs to one Facet (a SenseBot set to it): only that Facet hears.
        if (body.get("facet") instanceof String f && !f.isBlank())
            return rooms.reportFor(client, room, String.valueOf(body.get("event")), f, Boolean.TRUE.equals(body.get("look")));
        if (Boolean.TRUE.equals(body.get("sensor")) && names.isEmpty())
            return rooms.reportSensor(client, room, String.valueOf(body.get("event")));
        if (Boolean.TRUE.equals(body.get("look")) && names.isEmpty())
            return rooms.reportLooking(client, room, String.valueOf(body.get("event")));
        return rooms.report(client, room, String.valueOf(body.get("event")), names, strangers);
    }

    /** A Facet's presence watch: these people left its room. {"people": ["Alex"]} */
    @PostMapping("/people/left")
    public Map<String, Object> left(@RequestParam(defaultValue = "facet") String client, @RequestBody Map<String, Object> body) {
        Object p = body.get("people");
        people.left(client, p instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of());
        return Map.of("ok", true);
    }

    /**
     * A Facet checking in (see FacetTool.claim): the app and browsers send persona, pname, room and
     * asleep; a board sends only its name. Answers {messages: [{from, message, urgent}], others: [...]}.
     */
    @PostMapping("/facets/claim")
    public Map<String, Object> claimFacet(@RequestParam(defaultValue = "facet") String client,
                                          @RequestParam(required = false) String persona,
                                          @RequestParam(required = false) String pname,
                                          @RequestParam(required = false) String room,
                                          @RequestParam(defaultValue = "false") boolean asleep,
                                          @RequestParam(defaultValue = "false") boolean camera) {
        return facetTool.claim(client, persona, pname, room, asleep, camera);
    }

    /** A Facet began or stopped talking: the others in its room are told at once (FacetTool.room). */
    @PostMapping("/facets/room")
    public Map<String, Object> room(@RequestParam String client, @RequestParam(required = false) String room, @RequestBody Map<String, Object> body) {
        return Map.of("told", facetTool.room(client, room, body));
    }

    /**
     * A Facet that moves around says which devices it hears over Bluetooth, and is told its room (Near):
     * {"room": the one it believes it's in, "told": someone just told it, "heard": [{"id", "loss"}]}.
     */
    @PostMapping("/facets/near")
    public Map<String, Object> near(@RequestParam String client, @RequestBody Map<String, Object> body) {
        List<facet.mcp.tools.Near.Heard> heard = new java.util.ArrayList<>();
        if (body.get("heard") instanceof List<?> l) for (Object o : l)
            if (heard.size() < 32 && o instanceof Map<?, ?> m && m.get("id") instanceof Number id && m.get("loss") instanceof Number loss)
                heard.add(new facet.mcp.tools.Near.Heard(id.longValue(), loss.doubleValue()));
        String room = body.get("room") instanceof String r ? r.substring(0, Math.min(r.length(), 60)) : "";
        return near.hears(client.substring(0, Math.min(client.length(), 60)), room, Boolean.TRUE.equals(body.get("told")), heard);
    }

    /**
     * For Home Assistant automations and the like: {"message": "…", "to": "kitchen" (default every
     * Facet), "from": "The doorbell", "urgent": true}. A persona says it in its own words.
     */
    @PostMapping("/facets/announce")
    public Map<String, Object> announce(@RequestBody Map<String, Object> body) {
        Object m = body.get("message");
        if (!(m instanceof String msg) || msg.isBlank()) return Map.of("ok", false, "said", "Say what the message is.");
        String said = facetTool.announce(str(body.get("to")), msg, str(body.get("from")), Boolean.TRUE.equals(body.get("urgent")));
        return Map.of("ok", said.startsWith("Done") || said.contains("kept"), "said", said);
    }

    private static String str(Object o) { return o instanceof String s ? s : null; }

    /**
     * A Facet checking in: it came on, woke up or changed persona. Messages kept for the persona
     * it shows now are passed on to it (POST /api/relay) right away.
     */
    @PostMapping("/facets/hello")
    public Map<String, Object> hello(@RequestParam(defaultValue = "facet") String client) {
        facets.arrived();
        return Map.of("ok", true);
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return stats.snapshot();
    }

    /** Due reminders, each handed out once: whichever Facet asks first says it. */
    @PostMapping("/reminders/claim")
    public List<Map<String, Object>> claim(@RequestParam(defaultValue = "facet") String client) {
        // A reminder for a place (room, persona, Facet) or a person (the Facet where they are now).
        return reminders.claimDue(client, facets.byName(client).orElse(null),
                w -> facets.findFace(w).isPresent() || people.where(w).filter(PeopleBoard.Place::here).isPresent(),
                w -> people.at(w, client));
    }

    @GetMapping("/reminders")
    public List<Map<String, Object>> pending() {
        return reminders.pending();
    }
}
