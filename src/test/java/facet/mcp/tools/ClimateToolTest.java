package facet.mcp.tools;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClimateToolTest {

    private HttpServer server;
    private volatile int status = 200;
    private volatile String body = "{\"temperature_c\": 24.5, \"humidity\": 48.6, \"room\": \"Office\"}";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/climate", x -> {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    private ClimateTool tool(String... caps) {
        FacetNetwork net = new FacetNetwork(false);
        net.add(new FacetNetwork.Device("piFacet camera", "127.0.0.1", server.getAddress().getPort(), "camera",
                "Office", "", "", List.of(caps), "", ""));
        return new ClimateTool(net);
    }

    @Test
    void saysFahrenheitAndHumidity() {
        assertEquals("Office: 76°F, 49% humidity.", tool("camera", "climate").climate(null));
        assertEquals("Office: 76°F, 49% humidity.", tool("camera", "climate").climate("office"));
    }

    @Test
    void noSensorsOrNoRoom() {
        assertTrue(tool("camera").climate(null).startsWith("There are no temperature sensors"));
        assertTrue(tool("camera", "climate").climate("garage").contains("The sensors are in: Office"));
    }

    @Test
    void aSensorNotReading() {
        status = 503;
        body = "{\"error\": \"the sensor isn't reading\"}";
        assertEquals("Office: the sensor isn't reading right now.", tool("climate").climate(null));
    }

    @Test
    void conversion() {
        assertEquals(32.0, ClimateTool.fahrenheit(0), 1e-9);
        assertEquals(212.0, ClimateTool.fahrenheit(100), 1e-9);
    }
}
