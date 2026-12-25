package facet.mcp.tools;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The town at a spot, with no internet: the nearest place in GeoNames' list of places with 1,000
 * people or more (cities1000.txt, CC BY 4.0, download.geonames.org/export/dump/), with its region
 * from admin1CodesASCII.txt, both in <data-dir>/geonames/. "Town, ST" in the US (GeoNames' admin1
 * code there is the state's), else "Town, Region". Read the first time it's asked; about 150,000
 * places in a one-degree grid.
 */
@Service
public class TownIndex {

    static final double MAX_KM = 30;
    static final java.util.Set<String> SKIP = java.util.Set.of("PPLX", "PPLH", "PPLQ", "PPLW", "PPLCH");

    private final Path dir;
    private volatile boolean loaded;
    private float[] lat, lon;
    private String[] label;
    private final Map<Long, int[]> grid = new HashMap<>();

    @Autowired
    public TownIndex(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir) {
        this(Path.of(dataDir, "geonames"));
    }

    TownIndex(Path dir) { this.dir = dir; }

    /** True when the list is there to use. */
    public boolean available() { return Files.isReadable(dir.resolve("cities1000.txt")); }

    /** The nearest town within 30 km, "" when none is, or null without the list. */
    public String near(double la, double lo) {
        if (!available()) return null;
        load();
        if (label == null) return null;
        int best = -1;
        double bestKm = MAX_KM;
        int cy = (int) Math.floor(la), cx = (int) Math.floor(lo);
        for (int dy = -1; dy <= 1; dy++)
            for (int dx = -1; dx <= 1; dx++) {
                int[] cell = grid.get(key(cy + dy, cx + dx));
                if (cell == null) continue;
                for (int i : cell) {
                    double km = km(la, lo, lat[i], lon[i]);
                    if (km < bestKm) { bestKm = km; best = i; }
                }
            }
        return best < 0 ? "" : label[best];
    }

    static double km(double la1, double lo1, double la2, double lo2) {
        double r = Math.PI / 180, x = (lo2 - lo1) * r * Math.cos((la1 + la2) / 2 * r), y = (la2 - la1) * r;
        return Math.sqrt(x * x + y * y) * 6371;
    }

    private static long key(int y, int x) { return ((long) y << 32) ^ (x & 0xffffffffL); }

    private synchronized void load() {
        if (loaded) return;
        loaded = true;
        try {
            Map<String, String> regions = new HashMap<>();
            Path a1 = dir.resolve("admin1CodesASCII.txt");
            if (Files.isReadable(a1)) {
                try (BufferedReader r = Files.newBufferedReader(a1, StandardCharsets.UTF_8)) {
                    for (String line; (line = r.readLine()) != null; ) {
                        String[] f = line.split("\t");
                        if (f.length >= 3) regions.put(f[0], f[2]);
                    }
                }
            }
            List<float[]> pts = new ArrayList<>();
            List<String> names = new ArrayList<>();
            try (BufferedReader r = Files.newBufferedReader(dir.resolve("cities1000.txt"), StandardCharsets.UTF_8)) {
                for (String line; (line = r.readLine()) != null; ) {
                    String[] f = line.split("\t", -1);
                    if (f.length < 11) continue;
                    if (SKIP.contains(f[7])) continue;          // a city's sections, places gone or historical
                    String cc = f[8], a1code = f[10];
                    String region = "US".equals(cc) ? a1code : regions.getOrDefault(cc + "." + a1code, "");
                    String name = f[1].isEmpty() ? f[2] : f[1];
                    pts.add(new float[]{Float.parseFloat(f[4]), Float.parseFloat(f[5])});
                    names.add(region.isEmpty() ? name : name + ", " + region);
                }
            }
            int n = pts.size();
            lat = new float[n]; lon = new float[n]; label = names.toArray(new String[0]);
            Map<Long, List<Integer>> cells = new HashMap<>();
            for (int i = 0; i < n; i++) {
                lat[i] = pts.get(i)[0]; lon[i] = pts.get(i)[1];
                cells.computeIfAbsent(key((int) Math.floor(lat[i]), (int) Math.floor(lon[i])), k -> new ArrayList<>()).add(i);
            }
            cells.forEach((k, v) -> grid.put(k, v.stream().mapToInt(Integer::intValue).toArray()));
        } catch (IOException | RuntimeException e) {
            label = null;
        }
    }
}
