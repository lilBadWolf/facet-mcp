package facet.mcp.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Makes tool output easier for a small model to read aloud: removes box-drawing frames and
 * decoration lines, and collapses the spacing used to line up columns.
 */
public final class SpeechText {

    /** Box drawing, block elements and the double-line set used for frames. */
    private static final Pattern FRAME = Pattern.compile("[\\u2500-\\u259F]");
    /** A line made only of frame/rule characters once the frame is gone. */
    private static final Pattern RULE = Pattern.compile("^[\\s=\\-_*~.:#+|]*$");
    private static final Pattern SPACES = Pattern.compile("[ \\t]{2,}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private SpeechText() {}

    public static String clean(String text) {
        if (text == null || text.isEmpty()) return text;
        text = unwrap(text);
        List<String> out = new ArrayList<>();
        boolean blank = false;
        for (String raw : text.split("\\R", -1)) {
            String line = FRAME.matcher(raw).replaceAll(" ");
            line = SPACES.matcher(line).replaceAll(" ").strip();
            if (line.isEmpty() || RULE.matcher(line).matches()) {
                if (!blank && !out.isEmpty()) out.add("");
                blank = true;
                continue;
            }
            out.add(line);
            blank = false;
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return String.join("\n", out);
    }

    /**
     * Plain text some servers send wrapped in JSON: Spring AI as a string literal
     * ("\"Line one\\nLine two\""), Home Assistant as {"result": "..."}.
     */
    static String unwrap(String text) {
        String t = text.strip();
        boolean literal = t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"");
        if (!literal && !(t.startsWith("{\"result\"") && t.endsWith("}"))) return text;
        try {
            JsonNode n = JSON.readTree(t);
            if (n.isTextual()) return n.asText();
            if (n.isObject() && n.size() == 1 && n.get("result").isTextual()) return n.get("result").asText();
        } catch (Exception ignored) {
            // not JSON after all
        }
        return text;
    }

    /** The same result with every text block cleaned. */
    public static McpSchema.CallToolResult clean(McpSchema.CallToolResult r) {
        if (r == null || r.content() == null) return r;
        List<McpSchema.Content> content = new ArrayList<>();
        for (McpSchema.Content c : r.content()) {
            content.add(c instanceof McpSchema.TextContent t ? new McpSchema.TextContent(clean(t.text())) : c);
        }
        return new McpSchema.CallToolResult(content, r.isError());
    }
}
