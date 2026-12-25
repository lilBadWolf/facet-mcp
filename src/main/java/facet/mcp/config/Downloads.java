package facet.mcp.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipInputStream;

/**
 * Fetches, once, the files the server works from but doesn't carry: the two face models (OpenCV's
 * model zoo, 39 MB, checked against known hashes) and GeoNames' list of towns (11 MB, for a device
 * with a GPS). In the background after start; whatever is there already is left alone, and what
 * fails is tried again at the next start. mcp.downloads=false: never; put them there yourself.
 */
@Component
public class Downloads {

    private static final Logger log = LoggerFactory.getLogger(Downloads.class);

    /** One file: where it goes under the data folder, where from, its SHA-256 (null: it changes
     *  daily), and the name to take out of a zip (null: not a zip). */
    record Item(String to, String url, String sha256, String unzip) {}

    static final String ZOO = "https://github.com/opencv/opencv_zoo/raw/main/models/";
    static final String TOWNS = "https://download.geonames.org/export/dump/";
    static final List<Item> ITEMS = List.of(
            new Item("faces/face_detection_yunet_2023mar.onnx", ZOO + "face_detection_yunet/face_detection_yunet_2023mar.onnx",
                    "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4", null),
            new Item("faces/face_recognition_sface_2021dec.onnx", ZOO + "face_recognition_sface/face_recognition_sface_2021dec.onnx",
                    "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79", null),
            // the regions first: the town list is what says the lookup is ready
            new Item("geonames/admin1CodesASCII.txt", TOWNS + "admin1CodesASCII.txt", null, null),
            new Item("geonames/cities1000.txt", TOWNS + "cities1000.zip", null, "cities1000.txt"));

    private final Path data;
    private final boolean on;

    public Downloads(@Value("${mcp.hub.data-dir:${user.home}/.local/share/facet-mcp}") String dataDir,
                     @Value("${mcp.downloads:true}") boolean on) {
        this.data = Path.of(dataDir);
        this.on = on;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (on) Thread.ofVirtual().name("downloads").start(() -> fetchMissing(ITEMS));
    }

    void fetchMissing(List<Item> items) {
        List<Item> missing = items.stream().filter(i -> !Files.exists(data.resolve(i.to()))).toList();
        if (missing.isEmpty()) return;
        try (HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15)).build()) {
            for (Item i : missing) {
                try {
                    fetch(http, i);
                    log.info("Downloaded {}", i.to());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    log.warn("Couldn't download {} ({}): trying again at the next start", i.to(), e.toString());
                }
            }
        }
    }

    /** Into a .part file first, so a half one is never taken for the real thing. */
    private void fetch(HttpClient http, Item i) throws Exception {
        Path to = data.resolve(i.to()), part = to.resolveSibling(to.getFileName() + ".part");
        Files.createDirectories(to.getParent());
        try {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(i.url()))
                    .timeout(Duration.ofMinutes(2)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode());
                if (i.unzip() != null) unzip(in, i.unzip(), part);
                else save(in, i.sha256(), part);
            }
            Files.move(part, to, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    private static void save(InputStream in, String sha256, Path to) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (DigestInputStream d = new DigestInputStream(in, sha)) {
            Files.copy(d, to, StandardCopyOption.REPLACE_EXISTING);
        }
        if (sha256 != null && !sha256.equals(HexFormat.of().formatHex(sha.digest()))) {
            throw new IOException("not the file expected (its SHA-256 differs)");
        }
    }

    private static void unzip(InputStream in, String name, Path to) throws IOException {
        try (ZipInputStream z = new ZipInputStream(in)) {
            for (var e = z.getNextEntry(); e != null; e = z.getNextEntry()) {
                if (!e.getName().equals(name)) continue;
                Files.copy(z, to, StandardCopyOption.REPLACE_EXISTING);
                return;
            }
        }
        throw new IOException("no " + name + " in it");
    }
}
