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
 * Temperature and humidity from the sensors around the house: devices that announce themselves
 * (_facet._tcp) with "climate" in their caps and answer GET /api/climate with
 * {"temperature_c", "humidity", "room", "name"} (piFacet's DHT22, through pieye). Said in
 * Fahrenheit, the house's unit.
 */
@Service
public class ClimateTool {

    private final FacetNetwork net;
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();

    public ClimateTool(FacetNetwork net) { this.net = net; }

    static double fahrenheit(double c) { return c * 9 / 5 + 32; }

    @Tool(name = "room_climate", description = "The temperature (in Fahrenheit) and humidity indoors, from the "
            + "house's own sensors, by room. Use it when the user asks how warm, cold or humid it is inside or in a "
            + "room. For the weather outside, use get_weather instead.")
    public String climate(@ToolParam(required = false, description = "Which room, or leave it out for every sensor")
                          String room) {
        List<FacetNetwork.Device> sensors = net.devices().stream().filter(d -> d.caps().contains("climate")).toList();
        if (sensors.isEmpty()) return "There are no temperature sensors in the house right now.";
        String want = room == null ? "" : FacetNetwork.norm(room);
        List<FacetNetwork.Device> picked = want.isEmpty() ? sensors : sensors.stream()
                .filter(d -> FacetNetwork.norm(d.room()).contains(want) || FacetNetwork.norm(d.name()).contains(want)).toList();
        if (picked.isEmpty()) {
            return "No sensor in \"" + room + "\". The sensors are in: "
                    + String.join(", ", sensors.stream().map(d -> d.room().isEmpty() ? d.name() : d.room()).toList()) + ".";
        }
        List<CompletableFuture<String>> asks = picked.stream().map(d -> CompletableFuture.supplyAsync(() -> read(d))).toList();
        List<String> lines = new ArrayList<>();
        for (CompletableFuture<String> a : asks) lines.add(a.join());
        return String.join("\n", lines);
    }

    private String read(FacetNetwork.Device d) {
        String where = d.room().isEmpty() ? d.name() : d.room();
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/climate"))
                    .timeout(Duration.ofSeconds(12)).GET().build(), HttpResponse.BodyHandlers.ofString());
            JsonNode n = json.readTree(r.body());
            if (r.statusCode() != 200 || !n.has("temperature_c")) {
                return where + ": the sensor isn't reading right now.";
            }
            if (!n.path("room").asText("").isBlank()) where = n.path("room").asText();
            String out = String.format(Locale.ROOT, "%s: %.0f°F", where, fahrenheit(n.path("temperature_c").asDouble()));
            if (n.has("humidity")) out += String.format(Locale.ROOT, ", %.0f%% humidity", n.path("humidity").asDouble());
            return out + ".";
        } catch (Exception e) {
            return where + ": the sensor isn't answering.";
        }
    }
}
