package facet.mcp.tools;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WeatherToolTest {

    @Test
    void weatherCodes() {
        assertThat(WeatherTool.describe(0)).isEqualTo("clear sky");
        assertThat(WeatherTool.describe(95)).isEqualTo("thunderstorm");
        assertThat(WeatherTool.describe(1234)).isEqualTo("unknown conditions");
    }

    @Test
    void aqiLabels() {
        assertThat(WeatherTool.aqiLabel(33, true)).isEqualTo("good");
        assertThat(WeatherTool.aqiLabel(120, true)).isEqualTo("unhealthy for sensitive groups");
        assertThat(WeatherTool.aqiLabel(350, true)).isEqualTo("hazardous");
        assertThat(WeatherTool.aqiLabel(35, false)).isEqualTo("fair");
        assertThat(WeatherTool.aqiLabel(150, false)).isEqualTo("extremely poor");
    }

    @Test
    void clockTimes() {
        JsonNodeFactory f = JsonNodeFactory.instance;
        assertThat(WeatherTool.clock(f.textNode("2026-12-17T07:14"))).isEqualTo("7:14 AM");
        assertThat(WeatherTool.clock(f.textNode("2026-12-17T16:38"))).isEqualTo("4:38 PM");
        assertThat(WeatherTool.clock(f.nullNode())).isEmpty();
        assertThat(WeatherTool.clock(null)).isEmpty();
    }
}
