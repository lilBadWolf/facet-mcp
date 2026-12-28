package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * EyeBots with a speaker and microphones ("speaker" and "mic" in their caps): announcements
 * (POST /api/say), music (POST /api/music), and which one a Facet listens and speaks through. The
 * sound itself goes straight between the Facet and the EyeBot; eyebot_use only answers with the
 * choice, as a resource "facet:eyebot" the Facet takes for itself: {"name", "url", "listen",
 * "speak": "heard"|"always"|"never"}, or null for none.
 */
@Service
public class EyeBotTool {

    static final String CHOICE = "facet:eyebot";

    private final FacetNetwork net;
    // HTTP/1.1: a board's small server answers an HTTP/2 upgrade request with 400.
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();

    public EyeBotTool(FacetNetwork net) { this.net = net; }

    List<FacetNetwork.Device> all() {
        return net.devices().stream().filter(d -> !d.face() && !d.pull() && d.caps().contains("speaker")).toList();
    }

    private static String describe(FacetNetwork.Device d) { return d.name() + (d.room().isEmpty() ? " (no room set)" : " in the " + d.room()); }

    /** By name or room; the only one there is when none is named. Null: which one isn't clear. */
    FacetNetwork.Device pick(String where) {
        List<FacetNetwork.Device> all = all();
        String w = FacetNetwork.norm(where).replaceAll("\\s*eyebot$", "");
        if (w.isEmpty()) return all.size() == 1 ? all.get(0) : null;
        for (FacetNetwork.Device d : all) if (same(d.name(), w)) return d;
        for (FacetNetwork.Device d : all) if (same(d.room(), w)) return d;
        for (FacetNetwork.Device d : all) if (FacetNetwork.norm(d.name()).contains(w)) return d;
        return null;
    }

    /** "ED-E" is also heard as "Eddie" or "Ed E". */
    private static boolean same(String name, String w) {
        String a = sound(name), b = sound(w);
        return !a.isEmpty() && a.equals(b);
    }
    private static String sound(String s) {
        return FacetNetwork.norm(s).replace(" ", "").replaceAll("[kq]", "c").replaceAll("(.)\\1+", "$1").replaceAll("[iey]+$", "i");
    }

    private String which(String where) {
        List<FacetNetwork.Device> all = all();
        if (all.isEmpty()) return "There's no EyeBot with a speaker on the network right now.";
        return (where == null || where.isBlank() ? "Which one? " : "No EyeBot with a speaker is called \"" + where + "\" or in that room. ")
                + "There is: " + all.stream().map(EyeBotTool::describe).collect(Collectors.joining("; ")) + ".";
    }

    private JsonNode post(FacetNetwork.Device d, String path, Map<String, Object> body) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(d.base() + path)).timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode n = json.readTree(r.body());
        if (r.statusCode() != 200) throw new IllegalStateException(n.path("error").asText("it answered " + r.statusCode()));
        return n;
    }

    @Tool(name = "eyebot_say", description = "Announce something out loud through an EyeBot's speaker, in a plain announcer's "
            + "voice (for example that dinner is ready), in a room without a Facet. To have another persona pass a message on, use facet_tell instead.")
    public String say(@ToolParam(description = "What to announce, in a sentence or two") String message,
                      @ToolParam(description = "Which EyeBot, by its name or room; leave it out when there's only one", required = false) String eyebot) {
        if (message == null || message.isBlank()) return "Say what to announce.";
        FacetNetwork.Device d = pick(eyebot);
        if (d == null) return which(eyebot);
        try {
            post(d, "/api/say", Map.of("text", message.length() > 400 ? message.substring(0, 400) : message.trim()));
            return "Done: " + describe(d) + " is announcing it now.";
        } catch (Exception e) {
            return "Couldn't announce it on " + d.name() + ": " + e.getMessage();
        }
    }

    @Tool(name = "eyebot_music", description = "Play music from the house's collection out of an EyeBot's speaker, or pause, skip or stop "
            + "it there. Only when the user asks for it on an EyeBot or in a room that has one; music here is play_music.")
    public String music(@ToolParam(description = "play, next, pause, resume or stop") String action,
                        @ToolParam(description = "For play: an artist, song or folder; leave it out for anything", required = false) String query,
                        @ToolParam(description = "Which EyeBot, by its name or room; leave it out when there's only one", required = false) String eyebot) {
        FacetNetwork.Device d = pick(eyebot);
        if (d == null) return which(eyebot);
        String a = action == null || action.isBlank() ? "play" : action.trim().toLowerCase(Locale.ROOT);
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("action", a);
            if (query != null && !query.isBlank()) body.put("query", query.trim());
            JsonNode n = post(d, "/api/music", body);
            String title = n.path("title").asText(""), artist = n.path("artist").asText("");
            String song = title.isEmpty() ? "" : ": " + title + (artist.isEmpty() ? "" : " by " + artist);
            return switch (a) {
                case "stop" -> "Done: the music on " + d.name() + " is off.";
                case "pause" -> "Done: the music on " + d.name() + " is paused.";
                default -> "Done: playing on " + describe(d) + song + ".";
            };
        } catch (Exception e) {
            return "That didn't work on " + d.name() + ": " + e.getMessage();
        }
    }

    /** What eyebot_use answers. facet: who's asking (the Facet adds it, not the model). */
    public McpSchema.CallToolResult use(String eyebot, Boolean listen, String speak, boolean stop, String facet) {
        if (facet == null || facet.isBlank()) return text("Only a Facet can listen or speak through an EyeBot.", true);
        if (stop) return choice("Done: you hear and speak only through your own microphone and speaker again.", null);
        FacetNetwork.Device d = pick(eyebot);
        if (d == null) return text(which(eyebot), false);
        String how = speak == null ? "" : speak.trim().toLowerCase(Locale.ROOT);
        how = switch (how) { case "always", "never" -> how; default -> "heard"; };
        boolean hear = listen == null ? !how.equals("always") : listen;
        String host = "";
        try {
            JsonNode n = json.readTree(http.send(HttpRequest.newBuilder(URI.create(d.base() + "/api/info")).timeout(Duration.ofSeconds(4)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            host = n.path("host").asText("");
        } catch (Exception e) {
            return text(d.name() + " doesn't answer right now: " + e.getMessage(), false);
        }
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", d.name());
        c.put("url", host.matches("[A-Za-z0-9-]+") ? "http://" + host + ".local" : "http://" + d.address());
        c.put("listen", hear);
        c.put("speak", how);
        String said = "Set: " + (hear ? "you listen through " + describe(d) + ". People there call you by your name, or hold its talk button" : "you don't listen through " + describe(d))
                + switch (how) {
                    case "always" -> "; everything you say comes out there.";
                    case "never" -> "; you answer from your own speaker.";
                    default -> hear ? "; those answers come out there." : ".";
                };
        return choice(said, c);
    }

    private McpSchema.CallToolResult choice(String said, Map<String, Object> c) {
        String j;
        try { j = json.writeValueAsString(c); } catch (Exception e) { throw new IllegalStateException(e); }
        return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(said),
                new McpSchema.EmbeddedResource((McpSchema.Annotations) null, new McpSchema.TextResourceContents(CHOICE, "application/json", j))), false);
    }

    private static McpSchema.CallToolResult text(String s, boolean error) {
        return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(s)), error);
    }

    /** eyebot_use as a SyncToolSpecification (ToolHub registers it), as it answers with more than text. */
    public static McpServerFeatures.SyncToolSpecification useSpec(EyeBotTool eyebots) {
        McpSchema.JsonSchema schema = new McpSchema.JsonSchema("object", Map.of(
                "eyebot", Map.of("type", "string", "description", "Which EyeBot, by its name or room; leave it out when there's only one"),
                "listen", Map.of("type", "boolean", "description", "true: hear people near it who call you by name; false: don't"),
                "speak", Map.of("type", "string", "enum", List.of("heard", "always", "never"), "description",
                        "heard: only your answers to people there come out of it (the usual); always: everything you say does; never: nothing does"),
                "stop", Map.of("type", "boolean", "description", "true: stop using any EyeBot, back to your own microphone and speaker")),
                List.of(), false, null, null);
        McpSchema.Tool tool = new McpSchema.Tool("eyebot_use", "Listen and speak through an EyeBot",
                "Listen and speak through an EyeBot that has microphones and a speaker, so people in its room can talk with you there. "
                        + "Only when the user asks you to: 'listen in the kitchen', 'talk through ED-E', 'stop listening there'.",
                schema, null, null, null);
        return new McpServerFeatures.SyncToolSpecification(tool, (exchange, a) -> eyebots.use(str(a, "eyebot"),
                a != null && a.get("listen") instanceof Boolean b ? b : null, str(a, "speak"),
                a != null && Boolean.TRUE.equals(a.get("stop")), str(a, "facet")));
    }

    private static String str(Map<String, Object> args, String key) { return args != null && args.get(key) instanceof String s ? s : ""; }
}
