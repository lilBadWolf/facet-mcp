package facet.mcp.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

/**
 * "Is everything up?": checks the home lab's services (any HTTP answer counts as up, even
 * 401) and reports on this machine: uptime, load, memory, disk and CPU temperature.
 */
@Service
public class SystemStatusTool {

    private final Map<String, String> services = new LinkedHashMap<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @org.springframework.beans.factory.annotation.Autowired
    public SystemStatusTool(Environment env) {
        this(Binder.get(env).bind("mcp.status.services", Bindable.listOf(String.class)).orElse(List.of()));
    }

    /** "Name=url" entries. */
    SystemStatusTool(List<String> entries) {
        for (String e : entries) {
            int eq = e.indexOf('=');
            if (eq > 0) services.put(e.substring(0, eq).strip(), e.substring(eq + 1).strip());
        }
    }

    record Check(String name, boolean up, String detail) {}

    @Tool(name = "system_status", description = "Check whether the home lab is healthy: the AI model server, speech, "
            + "Home Assistant, Plex and other services, plus this server's uptime, load, memory, disk space and "
            + "temperature. Use for 'is everything up?', 'is Plex down?' or 'how's the server doing?'.")
    public String status() {
        List<CompletableFuture<Check>> checks = new ArrayList<>();
        for (Map.Entry<String, String> s : services.entrySet()) checks.add(check(s.getKey(), s.getValue()));
        List<Check> results = checks.stream().map(CompletableFuture::join).toList();
        List<String> down = results.stream().filter(c -> !c.up()).map(Check::name).toList();

        StringBuilder sb = new StringBuilder();
        if (results.isEmpty()) sb.append("No services are configured to check.\n");
        else if (down.isEmpty()) sb.append("All ").append(results.size()).append(" services are up.\n");
        else sb.append(down.size()).append(down.size() == 1 ? " service is down: " : " services are down: ")
                .append(String.join(", ", down)).append(".\n");
        for (Check c : results) sb.append("- ").append(c.name()).append(": ").append(c.detail()).append("\n");
        sb.append("\n").append(host());
        return sb.toString().strip();
    }

    /** The services in mcp.status.services, for the dashboard: name, up, detail. */
    public List<Map<String, Object>> checks() {
        List<CompletableFuture<Check>> asked = services.entrySet().stream().map(s -> check(s.getKey(), s.getValue())).toList();
        return asked.stream().map(CompletableFuture::join).map(c -> Map.<String, Object>of("name", c.name(), "up", c.up(), "detail", c.detail())).toList();
    }

    private CompletableFuture<Check> check(String name, String url) {
        long t0 = System.nanoTime();
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(4)).GET().build();
        } catch (IllegalArgumentException e) {
            return CompletableFuture.completedFuture(new Check(name, false, "bad URL " + url));
        }
        return http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                .handle((r, err) -> {
                    long ms = (System.nanoTime() - t0) / 1_000_000;
                    if (err != null) {
                        Throwable c = err.getCause() != null ? err.getCause() : err;
                        String why = c.getClass().getSimpleName().replace("Exception", "");
                        if (c instanceof java.net.ConnectException) why = "not answering";
                        if (c instanceof java.net.http.HttpTimeoutException) why = "timed out";
                        if (c instanceof java.nio.channels.UnresolvedAddressException) why = "name not found";
                        return new Check(name, false, "down (" + why + ")");
                    }
                    if (r.statusCode() >= 500) return new Check(name, false, "erroring (HTTP " + r.statusCode() + ")");
                    return new Check(name, true, "up, " + ms + " ms");
                });
    }

    String host() {
        List<String> parts = new ArrayList<>(machine());
        parts.add("tool server up " + span(ManagementFactory.getRuntimeMXBean().getUptime() / 1000));
        return "This server: " + String.join("; ", parts) + ".";
    }

    /** This machine, a few words each: how long it's been up, load, memory, disk, temperature. */
    public List<String> machine() {
        List<String> parts = new ArrayList<>();
        Double up = firstNumber(read("/proc/uptime"));
        if (up != null) parts.add("up " + span((long) (double) up));
        String load = read("/proc/loadavg");
        if (load != null) parts.add("load " + load.split("\\s+")[0] + " on " + Runtime.getRuntime().availableProcessors() + " cores");
        String mem = memory();
        if (mem != null) parts.add(mem);
        File root = new File("/");
        long total = root.getTotalSpace(), free = root.getUsableSpace();
        if (total > 0) {
            long pct = Math.round(100.0 * (total - free) / total);
            parts.add("disk " + pct + "% full (" + gb(free) + " GB free)" + (pct >= 90 ? ", getting full" : ""));
        }
        Double temp = cpuTemp();
        if (temp != null) parts.add(String.format(Locale.US, "CPU %.0f°C%s", temp, temp >= 85 ? ", running hot" : ""));
        return parts;
    }

    private static String memory() {
        String m = read("/proc/meminfo");
        if (m == null) return null;
        long total = 0, avail = 0;
        for (String line : m.split("\n")) {
            if (line.startsWith("MemTotal:")) total = Long.parseLong(line.replaceAll("\\D", ""));
            if (line.startsWith("MemAvailable:")) avail = Long.parseLong(line.replaceAll("\\D", ""));
        }
        if (total == 0) return null;
        return String.format(Locale.US, "memory %.1f of %.0f GB used", (total - avail) / 1048576.0, total / 1048576.0);
    }

    private static Double cpuTemp() {
        Path base = Path.of("/sys/class/thermal");
        if (!Files.isDirectory(base)) return null;
        Double best = null;
        try (Stream<Path> zones = Files.list(base)) {
            for (Path z : zones.filter(p -> p.getFileName().toString().startsWith("thermal_zone")).toList()) {
                String type = read(z.resolve("type").toString());
                Double t = firstNumber(read(z.resolve("temp").toString()));
                if (t == null) continue;
                t = t / 1000.0;
                if (type != null && type.strip().equals("x86_pkg_temp")) return t;
                if (best == null || t > best) best = t;
            }
        } catch (Exception e) {
            return best;
        }
        return best;
    }

    private static String read(String path) {
        try {
            return Files.readString(Path.of(path)).strip();
        } catch (Exception e) {
            return null;
        }
    }

    private static Double firstNumber(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Double.parseDouble(s.split("\\s+")[0]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long gb(long bytes) {
        return Math.round(bytes / 1e9);
    }

    static String span(long seconds) {
        long d = seconds / 86400, h = (seconds % 86400) / 3600, m = (seconds % 3600) / 60;
        if (d > 0) return d + (d == 1 ? " day" : " days") + (h > 0 ? " " + h + (h == 1 ? " hour" : " hours") : "");
        if (h > 0) return h + (h == 1 ? " hour" : " hours") + (m > 0 ? " " + m + " min" : "");
        return m + (m == 1 ? " minute" : " minutes");
    }
}
