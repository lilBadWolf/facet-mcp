package facet.mcp.tools;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensorsToolTest {

    private HttpServer server;
    private final Map<String, String> bodies = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws Exception {
        bodies.put("/api/radar", "{\"ok\":true,\"state\":\"still\",\"present\":true,\"move_cm\":0,\"still_cm\":152,\"detect_cm\":152}");
        bodies.put("/api/distance", "{\"ok\":true,\"mm\":1200,\"status\":\"ok\"}");
        bodies.put("/api/climate", "{\"temperature_c\":24.5,\"humidity\":48.6}");
        bodies.put("/api/location", "{\"ok\":true,\"fix\":true,\"used\":7,\"here\":{\"lat\":12.34567,\"lon\":-89.12345},"
                + "\"pps\":{\"pulsing\":true}}");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            String b = bodies.get(x.getRequestURI().getPath());
            byte[] out = (b == null ? "{}" : b).getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(b == null ? 404 : 200, out.length);
            x.getResponseBody().write(out);
            x.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private SensorsTool tool(String... caps) {
        FacetNetwork net = new FacetNetwork(false);
        net.add(new FacetNetwork.Device("SenseBot D898", "127.0.0.1", server.getAddress().getPort(), "sensor",
                "Office", "", "", List.of(caps), "", ""));
        return new SensorsTool(net);
    }

    @Test
    void saysEverythingASenseBotSenses() {
        String s = tool("presence", "distance", "climate", "location").sensors("office");
        assertEquals("SenseBot D898 (Office): someone there, still, about 5.0 ft away (radar); "
                + "rangefinder reads 1200 mm (3.9 ft); 76°F, 49% humidity; GPS fix with 7 satellites, time pulse ticking.", s);
        assertFalse(s.contains("12.3"), "coordinates are never said");
    }

    @Test
    void nobodyThereAndATown() {
        bodies.put("/api/radar", "{\"ok\":true,\"state\":\"nobody\",\"present\":false}");
        bodies.put("/api/location", "{\"gpsd\":true,\"fix\":false,\"sats_used\":0,\"place\":\"Springfield, IL\",\"saved\":{\"lat\":1,\"lon\":2}}");
        assertEquals("SenseBot D898 (Office): nobody there (radar); GPS has no fix now, position saved earlier, in Springfield, IL.",
                tool("presence", "location").sensors(null));
    }

    @Test
    void countsThePeopleATrackingRadarSees() {
        String one = "{\"id\":1,\"x_cm\":-78,\"y_cm\":171,\"cm\":188,\"speed_cms\":-16}";
        String two = "{\"id\":2,\"x_cm\":10,\"y_cm\":151,\"cm\":152,\"speed_cms\":0}";
        String radar = "{\"ok\":true,\"state\":\"moving\",\"present\":true,\"move_cm\":188,\"tracker\":{\"ok\":true,\"people\":[%s]}}";
        bodies.put("/api/radar", radar.formatted(one));
        assertEquals("SenseBot D898 (Office): someone there, about 6.2 ft away, coming closer to it (radar).", tool("presence").sensors(null));
        bodies.put("/api/radar", radar.formatted(one + "," + two));
        assertEquals("SenseBot D898 (Office): 2 people there: about 5.0 ft away, still; about 6.2 ft away, coming closer to it (radar).",
                tool("presence").sensors(null));
        // Nobody followed, but the other radar feels someone sitting still.
        bodies.put("/api/radar", "{\"ok\":true,\"state\":\"still\",\"present\":true,\"still_cm\":152,\"tracker\":{\"ok\":true,\"people\":[]}}");
        assertTrue(tool("presence").sensors(null).contains("someone there, still, about 5.0 ft away"));
    }

    @Test
    void noSensorsOrNoRoom() {
        assertTrue(tool("camera").sensors(null).startsWith("There are no sensors"));
        assertTrue(tool("presence").sensors("garage").contains("The sensors are: SenseBot D898 (Office)"));
    }

    @Test
    void readingsLeaveOutCoordinates() {
        bodies.put("/api/location", "{\"fix\":true,\"used\":7,\"here\":{\"lat\":12.34567,\"lon\":-89.1},\"saved\":{\"lat\":12.3,\"lon\":-89.1},\"place\":\"Springfield, IL\"}");
        var r = tool("presence", "location").readings(n -> "EyeBot 592C");
        assertEquals(1, r.size());
        assertEquals("EyeBot 592C", r.get(0).get("facet"));
        String loc = r.get(0).get("location").toString();
        assertFalse(loc.contains("12.3"), loc);
        assertTrue(loc.contains("\"saved\":true") && loc.contains("Springfield"), loc);
        assertTrue(r.get(0).get("radar").toString().contains("\"present\":true"));
    }

    @Test
    void aSensorNotReading() {
        bodies.remove("/api/distance");
        assertEquals("SenseBot D898 (Office): rangefinder not answering.", tool("distance").sensors(null));
    }
}
