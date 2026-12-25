package facet.mcp.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CorsConfigTest {

    @Test
    void theHomeNetworkAndNothingElse() {
        for (String ok : List.of("http://localhost", "http://localhost:8000", "http://127.0.0.1:47800", "http://facet.local",
                "http://tauri.localhost", "http://192.168.1.60", "http://192.168.50.4:8080", "http://10.0.0.7", "http://172.20.1.2", "https://192.168.1.60"))
            assertTrue(CorsConfig.home(ok), ok);
        for (String no : List.of("http://example.com", "http://192.168.1.evil.example", "http://localhost.evil.example",
                "http://local", "http://8.8.8.8", "http://172.32.0.1", "http://notlocalhost", "null", "file://", "http://10.0.0.7@evil.example"))
            assertFalse(CorsConfig.home(no), no);
    }

    @Test
    void yourOwnDomainCanBeAddedAndTheHomeNetworkTurnedOff() {
        var c = CorsConfig.rules(true, List.of("https://facet.example.com"));
        assertEquals("http://192.168.1.60", c.checkOrigin("http://192.168.1.60"));
        assertEquals("https://facet.example.com", c.checkOrigin("https://facet.example.com"));
        assertNull(c.checkOrigin("https://other.example.com"));
        assertNull(CorsConfig.rules(false, List.of()).checkOrigin("http://192.168.1.60"));
        assertNull(CorsConfig.rules(true, List.of()).checkOrigin("https://example.com"));
    }
}
