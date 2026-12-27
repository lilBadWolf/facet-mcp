package facet.mcp.hub;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records every tool call: which endpoint, which tool, how long, whether it failed or came
 * from the cache. Kept in memory for /stats and appended to calls.jsonl (rotated at 5 MB)
 * so allow-lists can be tuned from what the bots actually do.
 */
@Component
public class CallStats {

    private static final Logger log = LoggerFactory.getLogger(CallStats.class);
    private static final long MAX_LOG = 5L * 1024 * 1024;
    private static final int RECENT = 100;

    public record Call(String at, String profile, String tool, long ms, boolean error, boolean cached,
                       int chars, String args) {}

    private static final class Agg {
        long calls, errors, cached, totalMs, maxMs;
        String last;
    }

    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Agg> tools = new HashMap<>();
    private final Deque<Call> recent = new ArrayDeque<>();
    private final Instant since = Instant.now();

    public CallStats(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this.file = Path.of(dataDir, "calls.jsonl");
    }

    public synchronized void record(String profile, String tool, long ms, boolean error, boolean cached,
                                    int chars, String args) {
        String a = args == null ? "" : args.length() > 300 ? args.substring(0, 300) + "…" : args;
        Call c = new Call(Instant.now().toString(), profile, tool, ms, error, cached, chars, a);
        Agg g = tools.computeIfAbsent(tool, k -> new Agg());
        g.calls++;
        if (error) g.errors++;
        if (cached) g.cached++;
        g.totalMs += ms;
        g.maxMs = Math.max(g.maxMs, ms);
        g.last = c.at();
        recent.addFirst(c);
        while (recent.size() > RECENT) recent.removeLast();
        append(c);
    }

    private void append(Call c) {
        try {
            Files.createDirectories(file.getParent());
            if (Files.exists(file) && Files.size(file) > MAX_LOG) {
                Files.move(file, file.resolveSibling("calls.jsonl.1"), StandardCopyOption.REPLACE_EXISTING);
            }
            if (!Files.exists(file)) try {           // the arguments are what people asked for: owner-only
                Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
            } catch (UnsupportedOperationException ignored) { /* not a POSIX file system */ }
            Files.writeString(file, json.writeValueAsString(c) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Couldn't write call log {}: {}", file, e.getMessage());
        }
    }

    /** Totals per tool (busiest first) and the latest calls. */
    public synchronized Map<String, Object> snapshot() {
        List<Map<String, Object>> rows = new ArrayList<>();
        tools.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, Agg> e) -> -e.getValue().calls))
                .forEach(e -> {
                    Agg g = e.getValue();
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("tool", e.getKey());
                    r.put("calls", g.calls);
                    r.put("errors", g.errors);
                    r.put("cached", g.cached);
                    r.put("avgMs", g.calls == 0 ? 0 : g.totalMs / g.calls);
                    r.put("maxMs", g.maxMs);
                    r.put("last", g.last);
                    rows.add(r);
                });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("since", since.toString());
        out.put("log", file.toString());
        out.put("tools", rows);
        out.put("recent", List.copyOf(recent));
        return out;
    }
}
