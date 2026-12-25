package facet.mcp.hub;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bound from {@code mcp.hub.*}: the MCP endpoints ("profiles") this server offers, which
 * tools each one shows, result caching, and where tools keep their data.
 */
@Component
@ConfigurationProperties(prefix = "mcp.hub")
public class HubProperties {

    /** Profile name → endpoint settings. Order is kept. */
    private Map<String, ProfileProps> profiles = new LinkedHashMap<>();
    /** "tool=seconds" entries: successful results of these tools are reused for that long. */
    private List<String> cache = new ArrayList<>();

    public Map<String, ProfileProps> getProfiles() { return profiles; }
    public void setProfiles(Map<String, ProfileProps> profiles) { this.profiles = profiles; }
    public List<String> getCache() { return cache; }
    public void setCache(List<String> cache) { this.cache = cache; }

    public static class ProfileProps {
        /** SSE endpoint, e.g. /voice/sse. */
        private String sse;
        /** Where clients POST JSON-RPC, e.g. /voice/mcp/message. */
        private String message;
        /** Streamable HTTP endpoint, e.g. /voice/mcp. Default: the sse path with /sse made /mcp. */
        private String http;
        /** Tool-name globs this endpoint shows ("*" = all). */
        private List<String> include = new ArrayList<>(List.of("*"));
        /** Tool-name globs removed after include. */
        private List<String> exclude = new ArrayList<>();
        /** Clean results for speech (drop box drawing and decoration, collapse spacing). */
        private boolean speech;
        /** If set, the SSE endpoint needs this key (Bearer header or ?key=). Created if missing. */
        private String keyFile;

        public String getSse() { return sse; }
        public void setSse(String sse) { this.sse = sse; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public String getHttp() { return http; }
        public void setHttp(String http) { this.http = http; }
        public List<String> getInclude() { return include; }
        public void setInclude(List<String> include) { this.include = include; }
        public List<String> getExclude() { return exclude; }
        public void setExclude(List<String> exclude) { this.exclude = exclude; }
        public boolean isSpeech() { return speech; }
        public void setSpeech(boolean speech) { this.speech = speech; }
        public String getKeyFile() { return keyFile; }
        public void setKeyFile(String keyFile) { this.keyFile = keyFile; }
    }
}
