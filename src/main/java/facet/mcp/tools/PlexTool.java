package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** What's new and what's in progress on the Plex server. The token lives in a file outside git. */
@Service
public class PlexTool {

    private static final Logger log = LoggerFactory.getLogger(PlexTool.class);

    private final String url;
    private final Path tokenFile;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    public PlexTool(@Value("${mcp.plex.url:http://localhost:32400}") String url,
                    @Value("${mcp.plex.token-file:${mcp.config-dir:${user.home}/.config/facet-mcp}/plex-token}") String tokenFile) {
        this.url = url.replaceAll("/+$", "");
        this.tokenFile = Path.of(tokenFile);
    }

    /** Set up: the token is there. Without one its tools aren't offered. */
    public boolean configured() { return Files.isReadable(tokenFile); }

    @Tool(name = "plex_recently_added", description = "List what was recently added to the Plex media server: "
            + "movies, TV episodes or music. Use for 'anything new on Plex?' or 'what movies were added?'.")
    public String recentlyAdded(
            @ToolParam(description = "How many items, 1-15 (default 5)", required = false) Integer count,
            @ToolParam(description = "'movie', 'show' or 'music'; omit for everything", required = false) String type) {
        int n = count == null ? 5 : Math.max(1, Math.min(15, count));
        try {
            JsonNode items = get("/library/recentlyAdded?X-Plex-Container-Start=0&X-Plex-Container-Size=60");
            return format("Recently added to Plex", items, n, type, false);
        } catch (Exception e) {
            return problem(e);
        }
    }

    @Tool(name = "plex_on_deck", description = "List what's in progress or up next on Plex (the On Deck list), "
            + "e.g. for 'what was I watching?' or 'what's the next episode?'.")
    public String onDeck(@ToolParam(description = "How many items, 1-15 (default 5)", required = false) Integer count) {
        int n = count == null ? 5 : Math.max(1, Math.min(15, count));
        try {
            return format("On Deck in Plex", get("/library/onDeck"), n, null, true);
        } catch (Exception e) {
            return problem(e);
        }
    }

    static String format(String title, JsonNode container, int n, String type, boolean progress) {
        JsonNode items = container.path("MediaContainer").path("Metadata");
        String want = type == null ? "" : type.strip().toLowerCase(Locale.ROOT);
        Set<String> lines = new LinkedHashSet<>();
        long now = System.currentTimeMillis() / 1000;
        for (JsonNode m : items) {
            if (lines.size() == n) break;
            String t = m.path("type").asText();
            if (!want.isEmpty() && !kind(t).equals(want.startsWith("tv") ? "show" : want.replaceAll("s$", ""))) continue;
            String line = describe(m);
            if (progress && m.path("viewOffset").asLong(0) > 0 && m.path("duration").asLong(0) > 0) {
                line += ", " + Math.round(100.0 * m.path("viewOffset").asLong() / m.path("duration").asLong()) + "% watched";
            } else if (!progress && m.path("addedAt").asLong(0) > 0) {
                line += ", " + ago(now - m.path("addedAt").asLong());
            }
            lines.add(line);
        }
        if (lines.isEmpty()) return title + ": nothing" + (want.isEmpty() ? "" : " of type " + want) + ".";
        return title + ":\n- " + String.join("\n- ", lines);
    }

    private static String kind(String plexType) {
        return switch (plexType) {
            case "movie" -> "movie";
            case "episode", "season", "show" -> "show";
            case "album", "track", "artist" -> "music";
            default -> plexType;
        };
    }

    static String describe(JsonNode m) {
        String t = m.path("type").asText();
        return switch (t) {
            case "episode" -> m.path("grandparentTitle").asText() + " S" + m.path("parentIndex").asInt()
                    + "E" + m.path("index").asInt() + ", \"" + m.path("title").asText() + "\"";
            case "season" -> m.path("parentTitle").asText() + ", " + m.path("title").asText();
            case "movie" -> m.path("title").asText() + (m.has("year") ? " (" + m.path("year").asInt() + ")" : "");
            case "album" -> m.path("parentTitle").asText() + ", " + m.path("title").asText() + " (album)";
            case "track" -> m.path("grandparentTitle").asText() + ", " + m.path("title").asText();
            default -> m.path("title").asText();
        };
    }

    private static String ago(long seconds) {
        long h = seconds / 3600;
        if (h < 1) return "added just now";
        if (h < 48) return "added " + h + (h == 1 ? " hour ago" : " hours ago");
        return "added " + (h / 24) + " days ago";
    }

    private JsonNode get(String path) throws Exception {
        String token = Files.exists(tokenFile) ? Files.readString(tokenFile).strip() : "";
        if (token.isEmpty()) throw new IllegalStateException("Plex isn't set up yet: no token in " + tokenFile);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url + path))
                .timeout(Duration.ofSeconds(10)).header("Accept", "application/json")
                .header("X-Plex-Token", token).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 401) throw new IllegalStateException("Plex refused the token (HTTP 401)");
        if (r.statusCode() != 200) throw new IllegalStateException("Plex returned HTTP " + r.statusCode());
        return json.readTree(r.body());
    }

    private static String problem(Exception e) {
        log.warn("Plex lookup failed: {}", e.getMessage());
        return e instanceof IllegalStateException ? e.getMessage() : "Plex lookup failed: " + e.getMessage();
    }
}
