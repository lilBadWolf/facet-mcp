package facet.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

// Its own data folder and no network discovery or downloads: never a running server's data or keys.
@SpringBootTest(properties = {"mcp.hub.data-dir=${java.io.tmpdir}/mcp-context-test", "mcp.facets.discover=false",
        "mcp.config-dir=${java.io.tmpdir}/mcp-context-test/config", "mcp.downloads=false"})
class FacetMcpApplicationTests {

    @Test
    void contextLoads() {
    }
}
