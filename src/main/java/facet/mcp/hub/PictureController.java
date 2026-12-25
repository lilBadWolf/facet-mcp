package facet.mcp.hub;

import facet.mcp.tools.SafeUrl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Pictures for a Facet board screen, ready to draw: GET /picture?find=mallard+duck (the lead picture
 * of the best-matching Wikipedia article), GET /picture?url=https://… (a picture on the web, never the
 * home network), or POST /picture with a JPEG or PNG (a camera picture the board already has).
 * Fitted inside w x h (at most 480 x 480) and answered as raw RGB565, little-endian, row by row, with
 * X-Width, X-Height and X-Title (%-encoded) headers: the board needs no picture decoder.
 */
@RestController
public class PictureController {

    static final int MAX_SIDE = 480;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final String AGENT = "FacetToolServer/1.0 (home voice assistant; picture lookup)";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    record Found(String url, String title) {}

    private final java.nio.file.Path giphyKeyFile;
    private final String giphyRating;

    public PictureController(@Value("${mcp.giphy.key-file:${mcp.config-dir:${user.home}/.config/facet-mcp}/giphy-key}") String giphyKeyFile,
                             @Value("${mcp.giphy.rating:g}") String giphyRating) {
        this.giphyKeyFile = java.nio.file.Path.of(giphyKeyFile);
        this.giphyRating = giphyRating == null || giphyRating.isBlank() ? "g" : giphyRating.strip().toLowerCase();
    }

    /**
     * A GIF for query from GIPHY (rated as asked, else mcp.giphy.rating, G by default), one of the best few at random so
     * asking again isn’t always the same one. big: GIPHY’s 200-px-high rendition, else its 200-px-wide one
     * (smaller, for a board). Null when there’s no key or nothing matches.
     */
    Found findGif(String query, boolean big) throws Exception { return findGif(query, big, null); }

    /** GIPHY's ratings, mildest first; anything else asked for means the server's own. */
    static final List<String> RATINGS = List.of("g", "pg", "pg-13", "r");

    String rating(String asked) {
        String r = asked == null ? "" : asked.strip().toLowerCase();
        return RATINGS.contains(r) ? r : giphyRating;
    }

    Found findGif(String query, boolean big, String asked) throws Exception {
        if (!java.nio.file.Files.isReadable(giphyKeyFile)) return null;
        String key = java.nio.file.Files.readString(giphyKeyFile).strip();
        if (key.isEmpty()) return null;
        String q = URLEncoder.encode(query.length() > 50 ? query.substring(0, 50) : query, StandardCharsets.UTF_8);
        URI u = URI.create("https://api.giphy.com/v1/gifs/search?limit=8&lang=en&rating=" + rating(asked) + "&q=" + q + "&api_key=" + key);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(u).header("User-Agent", AGENT).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) return null;
        List<Found> found = gifs(json.readTree(r.body()), big);
        // Nothing for a long search ("celebration fireworks champagne toast"): its first two words.
        String[] words = query.strip().split("\\s+");
        if (found.isEmpty() && words.length > 2) return findGif(words[0] + " " + words[1], big, asked);
        return found.isEmpty() ? null : found.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(found.size()));
    }

    static List<Found> gifs(JsonNode answer, boolean big) {
        List<Found> out = new ArrayList<>();
        for (JsonNode g : answer.path("data")) {
            JsonNode im = g.path("images").path(big ? "fixed_height" : "fixed_width");
            String url = im.path("url").asText("");
            if (url.startsWith("https://")) out.add(new Found(url, g.path("title").asText("").replaceAll("(?i)\\s*GIF( by .*)?$", "").strip()));
        }
        return out;
    }

    /** GET /picture/gif/find?q=dancing+cat&rating=pg: {url, title, via} of a GIF from GIPHY, for the app (it loads it itself). */
    @GetMapping("/picture/gif/find")
    public ResponseEntity<Object> findGifForApp(@RequestParam String q, @RequestParam(required = false) String rating) {
        try {
            Found f = q == null || q.isBlank() ? null : findGif(q.strip(), true, rating);
            if (f == null) return ResponseEntity.status(404).body(java.util.Map.of("said", "Couldn’t find a GIF of that."));
            return ResponseEntity.ok(java.util.Map.of("url", f.url(), "title", f.title(), "via", "GIPHY"));
        } catch (Exception e) {
            return ResponseEntity.status(502).body(java.util.Map.of("said", "Couldn’t reach GIPHY."));
        }
    }

    /** GET /picture/gif?find=dancing+cat&max=240&rating=pg: a GIF from GIPHY made small for a board, its title in X-Title. */
    @GetMapping("/picture/gif")
    public ResponseEntity<byte[]> findGifForBoard(@RequestParam String find, @RequestParam(defaultValue = "240") int max,
                                                  @RequestParam(required = false) String rating) {
        try {
            Found f = find == null || find.isBlank() ? null : findGif(find.strip(), false, rating);
            if (f == null) return said(404, "Couldn’t find a GIF of " + find + ".");
            ResponseEntity<byte[]> small = smallGif(fetch(f.url()), max);
            if (!small.getStatusCode().is2xxSuccessful()) return small;
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "image/gif")
                    .header("X-Title", URLEncoder.encode(f.title(), StandardCharsets.UTF_8).replace("+", "%20"))
                    .body(small.getBody());
        } catch (IllegalArgumentException e) {
            return said(400, e.getMessage());
        } catch (Exception e) {
            return said(502, "Couldn’t get the GIF.");
        }
    }

    @GetMapping("/picture")
    public ResponseEntity<byte[]> picture(@RequestParam(required = false) String find, @RequestParam(required = false) String url,
                                          @RequestParam(defaultValue = "460") int w, @RequestParam(defaultValue = "460") int h) {
        try {
            String title = "";
            if (find != null && !find.isBlank()) {
                Found f = findOnWikipedia(find.strip(), Math.max(w, h));
                if (f == null) return said(404, "Couldn\u2019t find a picture of " + find.strip() + ".");
                url = f.url();
                title = f.title();
            }
            if (url == null || url.isBlank()) return said(400, "Say what to show (find or url).");
            return answer(fetch(url), w, h, title);
        } catch (IllegalArgumentException e) {
            return said(400, e.getMessage());
        } catch (Exception e) {
            return said(502, "Couldn\u2019t get the picture.");
        }
    }

    @PostMapping("/picture")
    public ResponseEntity<byte[]> convert(@RequestBody byte[] body, @RequestParam(defaultValue = "460") int w,
                                          @RequestParam(defaultValue = "460") int h, @RequestParam(defaultValue = "") String title) {
        if (body.length > MAX_BYTES) return said(413, "That picture is too big.");
        try {
            return answer(body, w, h, title);
        } catch (Exception e) {
            return said(400, "That picture can\u2019t be shown.");
        }
    }


    /**
     * A GIF made small for a Facet board’s screen: POST /picture/gif?max=240 with a GIF (a GIF face’s, from
     * Studio’s Send to device). Fitted inside max x max, at most 15 frames a second and 12 seconds, its own
     * 128-colour palette, looping. ffmpeg does it.
     */
    @PostMapping("/picture/gif")
    public ResponseEntity<byte[]> smallGif(@RequestBody byte[] gif, @RequestParam(defaultValue = "240") int max) {
        if (gif.length > MAX_BYTES) return said(413, "That GIF is too big.");
        if (gif.length < 6 || gif[0] != 'G' || gif[1] != 'I' || gif[2] != 'F') return said(400, "That isn’t a GIF.");
        int m = Math.max(32, Math.min(MAX_SIDE, max));
        java.nio.file.Path in = null, out = null;
        try {
            in = java.nio.file.Files.createTempFile("facet-gif-in", ".gif");
            out = java.nio.file.Files.createTempFile("facet-gif-out", ".gif");
            java.nio.file.Files.write(in, gif);
            String vf = "scale='min(" + m + ",iw)':'min(" + m + ",ih)':force_original_aspect_ratio=decrease:flags=lanczos,"
                    + "split[a][b];[a]palettegen=max_colors=128:stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=5:diff_mode=rectangle";
            Process ff = new ProcessBuilder("ffmpeg", "-hide_banner", "-loglevel", "error", "-y", "-i", in.toString(),
                    "-t", "12", "-fpsmax", "15", "-vf", vf, "-loop", "0", out.toString())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!ff.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) { ff.destroyForcibly(); return said(504, "Shrinking that GIF took too long."); }
            if (ff.exitValue() != 0) return said(400, "That GIF couldn’t be read.");
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "image/gif").body(java.nio.file.Files.readAllBytes(out));
        } catch (Exception e) {
            return said(500, "Couldn’t shrink that GIF.");
        } finally {
            for (java.nio.file.Path f : new java.nio.file.Path[]{in, out}) if (f != null) try { java.nio.file.Files.deleteIfExists(f); } catch (Exception ignored) { }
        }
    }

    private ResponseEntity<byte[]> answer(byte[] picture, int w, int h, String title) throws Exception {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(picture));
        if (img == null) throw new IllegalArgumentException("That isn\u2019t a picture this server can read.");
        BufferedImage fit = fit(img, clamp(w), clamp(h));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/octet-stream")
                .header("X-Width", Integer.toString(fit.getWidth()))
                .header("X-Height", Integer.toString(fit.getHeight()))
                .header("X-Title", URLEncoder.encode(title == null ? "" : title, StandardCharsets.UTF_8).replace("+", "%20"))
                .body(rgb565(fit));
    }

    private static ResponseEntity<byte[]> said(int status, String why) {
        return ResponseEntity.status(status)
                .header("X-Title", URLEncoder.encode(why, StandardCharsets.UTF_8).replace("+", "%20"))
                .header(HttpHeaders.CONTENT_TYPE, "text/plain; charset=utf-8")
                .body(why.getBytes(StandardCharsets.UTF_8));
    }

    static int clamp(int v) { return Math.max(16, Math.min(MAX_SIDE, v)); }

    /** Scaled to fit inside w x h, keeping its shape (never larger than it is, unless tiny). */
    static BufferedImage fit(BufferedImage img, int w, int h) {
        double s = Math.min((double) w / img.getWidth(), (double) h / img.getHeight());
        if (s > 1 && Math.max(img.getWidth(), img.getHeight()) >= 200) s = 1;
        int nw = Math.max(1, (int) Math.round(img.getWidth() * s)), nh = Math.max(1, (int) Math.round(img.getHeight() * s));
        nw = Math.min(nw, w); nh = Math.min(nh, h);
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setColor(java.awt.Color.BLACK);
        g.fillRect(0, 0, nw, nh);
        g.drawImage(img, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    /** RGB565, little-endian, row by row (LVGL LV_COLOR_FORMAT_RGB565). */
    static byte[] rgb565(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        byte[] out = new byte[w * h * 2];
        int i = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = img.getRGB(x, y);
                int v = ((p >> 8) & 0xF800) | ((p >> 5) & 0x07E0) | ((p >> 3) & 0x001F);
                out[i++] = (byte) v;
                out[i++] = (byte) (v >> 8);
            }
        }
        return out;
    }

    /**
     * A picture for query from Wikipedia: the best-matching article’s lead picture, or, when that’s a
     * drawing (often a logo: the Eiffel Tower’s is), a photo from that same article; failing that, the
     * next articles’ lead photos, then the drawing. Null when there’s nothing.
     */
    Found findOnWikipedia(String query, int size) throws Exception {
        String q = URLEncoder.encode(query.length() > 100 ? query.substring(0, 100) : query, StandardCharsets.UTF_8);
        int px = Math.max(200, Math.min(960, size));
        JsonNode search = api("action=query&format=json&generator=search&gsrlimit=5&prop=pageimages&piprop=thumbnail"
                + "&pilicense=any&pithumbsize=" + px + "&gsrsearch=" + q);
        List<JsonNode> pages = pages(search);
        if (pages.isEmpty()) return null;
        JsonNode top = pages.get(0);
        String src = top.path("thumbnail").path("source").asText("");
        if (!src.isEmpty() && !drawing(src)) return new Found(src, top.path("title").asText(""));
        String title = top.path("title").asText("");
        Found photo = photo(api("action=query&format=json&generator=images&gimlimit=50&prop=imageinfo&iiprop=url%7Cmime"
                + "&iiurlwidth=" + px + "&titles=" + URLEncoder.encode(title, StandardCharsets.UTF_8)), title);
        if (photo != null) return photo;
        Found next = pick(search);
        if (next != null && !drawing(next.url())) return next;
        return !src.isEmpty() ? new Found(src, title) : next;
    }

    private JsonNode api(String query) throws Exception {
        URI u = URI.create("https://en.wikipedia.org/w/api.php?" + query);
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(u).header("User-Agent", AGENT).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Wikipedia answered " + r.statusCode());
        return json.readTree(r.body());
    }

    static List<JsonNode> pages(JsonNode answer) {
        List<JsonNode> pages = new ArrayList<>();
        answer.path("query").path("pages").forEach(pages::add);
        pages.sort(Comparator.comparingInt(p -> p.path("index").asInt(99)));
        return pages;
    }

    static boolean drawing(String url) { return url.toLowerCase().contains(".svg"); }

    /** The first lead photo among the search results (a drawing only if there’s nothing else), or null. */
    static Found pick(JsonNode answer) {
        JsonNode any = null;
        for (JsonNode p : pages(answer)) {
            String src = p.path("thumbnail").path("source").asText("");
            if (src.isEmpty()) continue;
            if (any == null) any = p;
            if (!drawing(src)) return new Found(src, p.path("title").asText(""));
        }
        return any == null ? null : new Found(any.path("thumbnail").path("source").asText(), any.path("title").asText(""));
    }

    /** Of an article’s pictures, the photo whose file name has most of the title’s words in it (one at least), or null. */
    static Found photo(JsonNode answer, String title) {
        String[] words = title.toLowerCase().replaceAll("[^\\p{L}\\p{N} ]", " ").split("\\s+");
        Found best = null;
        int bestScore = -1;
        for (JsonNode p : pages(answer)) {
            JsonNode info = p.path("imageinfo").path(0);
            if (!"image/jpeg".equals(info.path("mime").asText())) continue;
            String url = info.path("thumburl").asText(info.path("url").asText(""));
            if (url.isEmpty()) continue;
            String name = p.path("title").asText("").toLowerCase();
            int score = 0;
            for (String w : words) if (w.length() > 2 && name.contains(w)) score++;
            if (score > 0 && score > bestScore) { bestScore = score; best = new Found(url, title); }
        }
        return best;
    }

    /** A picture from the web: never the home network, redirects checked too, at most 8 MB. */
    private byte[] fetch(String url) throws Exception {
        String at = url;
        for (int hop = 0; hop < 4; hop++) {
            URI u = SafeUrl.check(at);
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(u).header("User-Agent", AGENT).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() / 100 == 3) {
                at = u.resolve(r.headers().firstValue("Location").orElseThrow()).toString();
                continue;
            }
            if (r.statusCode() != 200) throw new IllegalArgumentException("That address didn\u2019t give a picture.");
            if (r.body().length > MAX_BYTES) throw new IllegalArgumentException("That picture is too big.");
            return r.body();
        }
        throw new IllegalArgumentException("That address sends you around in circles.");
    }
}
