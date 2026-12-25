package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * What the house's sensor devices sense right now, by room: devices that announce themselves
 * (_facet._tcp) with "presence", "distance", "location" or "climate" in their caps (a SenseBot's
 * radar, laser rangefinder, GPS and DHT22; piFacet's GPS and DHT22). One line per device, read
 * from GET /api/radar, /api/distance, /api/location and /api/climate. Coordinates are never
 * said: only the town, if the device found one, and how good the fix is.
 */
@Service
public class SensorsTool {

    static final List<String> SENSES = List.of("presence", "distance", "location", "climate");

    private final FacetNetwork net;
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();

    public SensorsTool(FacetNetwork net) { this.net = net; }

    @Tool(name = "room_sensors", description = "What the house's sensors pick up right now, by room: whether "
            + "someone is there (radar, and whether they're moving or still, and how far away; some radars also count "
            + "the people they can see, up to three, and where each is heading), the distance a "
            + "laser rangefinder reads, the temperature and humidity, and whether a GPS has a fix and the town "
            + "it found. Use it when the user asks whether anyone or how many people are in a room, what a room's sensors say, or "
            + "what the sensors are doing.")
    public String sensors(@ToolParam(required = false, description = "Which room or sensor, or leave it out for all of them")
                          String room) {
        List<FacetNetwork.Device> all = net.devices().stream()
                .filter(d -> d.caps().stream().anyMatch(SENSES::contains)).toList();
        if (all.isEmpty()) return "There are no sensors in the house right now.";
        String want = room == null ? "" : FacetNetwork.norm(room);
        List<FacetNetwork.Device> picked = want.isEmpty() ? all : all.stream()
                .filter(d -> FacetNetwork.norm(d.room()).contains(want) || FacetNetwork.norm(d.name()).contains(want)).toList();
        if (picked.isEmpty()) {
            return "No sensors in \"" + room + "\". The sensors are: "
                    + String.join(", ", all.stream().map(SensorsTool::label).toList()) + ".";
        }
        List<CompletableFuture<String>> asks = picked.stream().map(d -> CompletableFuture.supplyAsync(() -> read(d))).toList();
        List<String> lines = new ArrayList<>();
        for (CompletableFuture<String> a : asks) lines.add(a.join());
        return String.join("\n", lines);
    }

    /** Each sensor device's raw readings, coordinates removed (see HubController /sensors). */
    public List<java.util.Map<String, Object>> readings(java.util.function.Function<String, String> owner) {
        List<FacetNetwork.Device> all = net.devices().stream()
                .filter(d -> d.caps().stream().anyMatch(SENSES::contains)).toList();
        List<CompletableFuture<java.util.Map<String, Object>>> asks = all.stream().map(d -> CompletableFuture.supplyAsync(() -> {
            java.util.Map<String, Object> o = new java.util.LinkedHashMap<>();
            o.put("name", d.name());
            o.put("room", d.room());
            o.put("kind", d.kind());
            String f = owner == null ? null : owner.apply(d.name());
            o.put("facet", f == null ? "" : f);
            o.put("caps", d.caps());
            if (d.caps().contains("presence")) o.put("radar", get(d, "/api/radar"));
            if (d.caps().contains("distance")) o.put("distance", get(d, "/api/distance"));
            if (d.caps().contains("climate")) o.put("climate", get(d, "/api/climate"));
            if (d.caps().contains("location")) {
                JsonNode n = get(d, "/api/location");
                if (n instanceof com.fasterxml.jackson.databind.node.ObjectNode on) {
                    on.remove(List.of("here", "lat", "lon"));
                    if (on.has("saved")) on.put("saved", !on.path("saved").isNull());
                }
                o.put("location", n);
            }
            return o;
        })).toList();
        List<java.util.Map<String, Object>> out = new ArrayList<>();
        for (CompletableFuture<java.util.Map<String, Object>> a : asks) out.add(a.join());
        return out;
    }

    static String label(FacetNetwork.Device d) {
        return d.room().isEmpty() ? d.name() : d.name() + " (" + d.room() + ")";
    }

    private String read(FacetNetwork.Device d) {
        List<String> parts = new ArrayList<>();
        if (d.caps().contains("presence")) parts.add(presence(get(d, "/api/radar")));
        if (d.caps().contains("distance")) parts.add(distance(get(d, "/api/distance")));
        if (d.caps().contains("climate")) parts.add(climate(get(d, "/api/climate")));
        if (d.caps().contains("location")) parts.add(location(get(d, "/api/location")));
        return label(d) + ": " + String.join("; ", parts) + ".";
    }

    private JsonNode get(FacetNetwork.Device d, String path) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + path))
                    .timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return r.statusCode() == 200 ? json.readTree(r.body()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String feet(double cm) {
        double ft = cm / 30.48;
        return ft < 10 ? String.format(Locale.ROOT, "%.1f ft", ft) : String.format(Locale.ROOT, "%.0f ft", ft);
    }

    static String presence(JsonNode n) {
        if (n == null) return "radar not answering";
        if (!n.path("ok").asBoolean()) return "radar not reading";
        if (!n.path("present").asBoolean()) return "nobody there (radar)";
        JsonNode people = n.path("tracker").path("people");
        if (!people.isEmpty()) return people(people);
        String state = n.path("state").asText("");
        double cm = state.startsWith("moving") ? n.path("move_cm").asDouble() : n.path("still_cm").asDouble();
        if (cm <= 0) cm = n.path("detect_cm").asDouble();
        String how = state.equals("moving") ? "moving" : state.equals("still") ? "still" : "";
        return "someone there" + (how.isEmpty() ? "" : ", " + how) + (cm > 0 ? ", about " + feet(cm) + " away" : "") + " (radar)";
    }

    /** Whom an LD2450 follows: how many (it stops at three, and loses people who sit still), each by how far. */
    static String people(JsonNode people) {
        List<JsonNode> near = new ArrayList<>();
        people.forEach(near::add);
        near.sort(java.util.Comparator.comparingDouble(p -> p.path("cm").asDouble()));
        List<String> each = near.stream().map(p -> {
            int v = p.path("speed_cms").asInt();
            return "about " + feet(p.path("cm").asDouble()) + " away, " + (v > 0 ? "moving away from it" : v < 0 ? "coming closer to it" : "still");
        }).toList();
        int n = near.size();
        return (n == 1 ? "someone there, " : (n >= 3 ? "at least " : "") + n + " people there: ") + String.join("; ", each) + " (radar)";
    }

    static String distance(JsonNode n) {
        if (n == null) return "rangefinder not answering";
        if (!n.path("ok").asBoolean() || !n.has("mm")) return "rangefinder not reading";
        double mm = n.path("mm").asDouble();
        return String.format(Locale.ROOT, "rangefinder reads %.0f mm (%s)", mm, feet(mm / 10));
    }

    static String climate(JsonNode n) {
        if (n == null || !n.has("temperature_c")) return "temperature sensor not reading";
        String out = String.format(Locale.ROOT, "%.0f°F", ClimateTool.fahrenheit(n.path("temperature_c").asDouble()));
        if (n.has("humidity")) out += String.format(Locale.ROOT, ", %.0f%% humidity", n.path("humidity").asDouble());
        return out;
    }

    static String location(JsonNode n) {
        if (n == null) return "GPS not answering";
        String place = n.path("place").asText("");
        int sats = n.has("used") ? n.path("used").asInt() : n.path("sats_used").asInt();
        String out;
        if (n.path("fix").asBoolean()) out = sats > 0 ? "GPS fix with " + sats + " satellites" : "GPS has a fix";
        else if (n.has("saved") && !n.path("saved").isNull()) out = "GPS has no fix now, position saved earlier";
        else out = "GPS has no fix yet";
        if (!place.isBlank()) out += ", in " + place;
        JsonNode pps = n.path("pps");
        if (pps.path("pulsing").asBoolean()) out += ", time pulse ticking";
        return out;
    }
}
