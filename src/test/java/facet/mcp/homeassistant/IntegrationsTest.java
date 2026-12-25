package facet.mcp.homeassistant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class IntegrationsTest {

    @Test
    void addressesAreTrimmedToTheBase() {
        assertThat(Integrations.base("https://ha.example/api/mcp")).isEqualTo("https://ha.example");
        assertThat(Integrations.base("http://homeassistant.local:8123/")).isEqualTo("http://homeassistant.local:8123");
        assertThat(Integrations.base("http://ha:8123/api/")).isEqualTo("http://ha:8123");
    }

    @Test
    void theServersConfigUntilSettingsSaveOne(@TempDir Path dir) {
        Integrations i = new Integrations(dir.toString(), "https://ha.example/api/mcp", "/nonexistent");
        assertThat(i.haBase()).isEqualTo("https://ha.example");
        assertThat(i.haFrom()).isEqualTo("server");
        assertThat(i.haMcpUrl()).isEqualTo("https://ha.example/api/mcp");
        int[] changed = {0};
        i.onChange(() -> changed[0]++);
        assertThat(i.setHa("ftp://nope", "t")).contains("http://");
        i.setHa("http://127.0.0.1:9/", "secret");                 // nothing listens: saved anyway
        assertThat(changed[0]).isEqualTo(1);
        assertThat(i.haFrom()).isEqualTo("settings");
        assertThat(i.haToken()).isEqualTo("secret");
        assertThat(i.setHa("", null)).isEqualTo("Home Assistant is disconnected.");
        assertThat(i.haBase()).isEmpty();
        assertThat(i.haMcpUrl()).isEmpty();
    }

    @Test
    void picksCamerasAndKeepsThem(@TempDir Path dir) {
        Integrations i = new Integrations(dir.toString(), "https://ha.example/api/mcp", "/nonexistent");
        assertThat(i.setHaCamera("light.kitchen", true, null, null)).contains("isn't a camera");
        assertThat(i.setHaCamera("camera.front_door", true, "Front door", "Porch")).contains("can look through");
        assertThat(i.setHaCamera("camera.coop", true, "", "")).contains("\"coop\"");
        Integrations again = new Integrations(dir.toString(), "", "/nonexistent");
        assertThat(again.haCameras()).extracting(Integrations.Cam::name).containsExactly("Front door", "coop");
        assertThat(again.haBase()).isEqualTo("https://ha.example");     // picking kept the server's address
        again.setHaCamera("camera.coop", false, null, null);
        assertThat(again.haCameras()).hasSize(1);
    }
}
