package facet.mcp.tools;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Reads the main text of a public web page, short enough to talk about. Unlike
 * a plain fetch it refuses anything on the local network (every redirect is checked too),
 * so it's safe to offer to any bot.
 */
@Service
public class ReadArticleTool {

    private static final Logger log = LoggerFactory.getLogger(ReadArticleTool.class);
    private static final int MAX_BYTES = 3_000_000;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Tool(name = "read_article", description = "Read the main text of a public web page or article, e.g. one found "
            + "with web_search or news_headlines, so you can summarize it or answer questions about it. "
            + "Returns the title and up to max_chars of text.")
    public String read(
            @ToolParam(description = "The page's full URL (http or https)") String url,
            @ToolParam(description = "Most characters of text to return, 500-10000 (default 3000)", required = false)
            Integer max_chars) {
        int max = max_chars == null ? 3000 : Math.max(500, Math.min(10000, max_chars));
        try {
            URI u = SafeUrl.check(url);
            HttpResponse<String> r = null;
            for (int hop = 0; hop < 6; hop++) {
                r = http.send(HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(15))
                        .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/131 Safari/537.36")
                        .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                        .GET().build(), HttpResponse.BodyHandlers.ofString());
                int code = r.statusCode();
                if (code >= 300 && code < 400 && r.headers().firstValue("Location").isPresent()) {
                    u = SafeUrl.check(u.resolve(r.headers().firstValue("Location").get()).toString());
                    continue;
                }
                break;
            }
            if (r == null || r.statusCode() >= 300) {
                return "Couldn't read the page: HTTP " + (r == null ? "?" : r.statusCode());
            }
            String type = r.headers().firstValue("Content-Type").orElse("text/html").toLowerCase();
            String body = r.body();
            if (body.length() > MAX_BYTES) body = body.substring(0, MAX_BYTES);
            if (type.contains("text/plain")) return clip(u.getHost() + "\n\n" + body.strip(), max);
            if (!type.contains("html") && !type.contains("xml")) {
                return "That address isn't a web page (it's " + type.split(";")[0] + ").";
            }
            return extract(body, u.toString(), max);
        } catch (IllegalArgumentException e) {
            return "Can't read that: " + e.getMessage();
        } catch (Exception e) {
            log.warn("read_article failed for {}: {}", url, e.toString());
            return "Couldn't read the page: " + e.getMessage();
        }
    }

    static String extract(String html, String url, int max) {
        Document doc = Jsoup.parse(html, url);
        String title = doc.select("meta[property=og:title]").attr("content");
        if (title.isBlank()) title = doc.title();
        doc.select("script, style, noscript, nav, header, footer, aside, form, iframe, svg, button, figure figcaption,"
                + " [role=navigation], [role=banner], [role=contentinfo], [aria-hidden=true], .advertisement, .ad, .ads,"
                + " .newsletter, .related, .share, .social, .comments, #comments").remove();
        Element root = best(doc);
        Set<String> lines = new LinkedHashSet<>();
        for (Element e : root.select("h1, h2, h3, p, li, blockquote, pre")) {
            String t = e.text().strip();
            if (t.length() >= 3 && !(e.tagName().equals("li") && t.length() < 25 && e.select("a").size() > 0)) lines.add(t);
        }
        String text = String.join("\n", lines);
        if (text.length() < 200) text = root.text();
        String host = URI.create(url).getHost();
        return clip((title.isBlank() ? "" : title.strip() + "\n") + host + "\n\n" + text.strip(), max);
    }

    /** The article element with the most text, else main, else the body. */
    private static Element best(Document doc) {
        Element pick = null;
        for (Element a : doc.select("article, [itemprop=articleBody], main, [role=main], #content, .content, .post, .entry-content")) {
            if (pick == null || a.text().length() > pick.text().length()) pick = a;
        }
        if (pick != null && pick.text().length() > 300) return pick;
        return doc.body() != null ? doc.body() : doc;
    }

    private static String clip(String s, int max) {
        if (s.length() <= max) return s;
        int cut = s.lastIndexOf(' ', max);
        return s.substring(0, cut > max * 0.8 ? cut : max) + " […]";
    }
}
