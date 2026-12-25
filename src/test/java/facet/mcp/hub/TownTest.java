package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TownTest {
    private static String town(String json) throws Exception {
        return HubController.townOf(new ObjectMapper().readTree(json));
    }

    @Test
    void usTownsGetTheStateCode() throws Exception {
        assertEquals("Springfield, IL", town("{\"city\":\"Springfield\",\"country_code\":\"us\",\"ISO3166-2-lvl4\":\"US-IL\"}"));
        assertEquals("Smallville, KS", town("{\"village\":\"Smallville\",\"country_code\":\"us\",\"ISO3166-2-lvl4\":\"US-KS\"}"));
    }

    @Test
    void elsewhereTheRegion() throws Exception {
        assertEquals("Lyon, Auvergne-Rhone-Alpes", town("{\"city\":\"Lyon\",\"country_code\":\"fr\",\"state\":\"Auvergne-Rhone-Alpes\"}"));
        assertEquals("", town("{\"country_code\":\"us\"}"));
    }
}
