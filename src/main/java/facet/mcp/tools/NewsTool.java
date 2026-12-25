package facet.mcp.tools;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/**
 * Current headlines from Google News RSS (free, no API key): top stories, a section
 * such as sports or technology, or a search. Returns a short list, sized for a spoken answer.
 */
@Service
public class NewsTool {

    private static final Logger log = LoggerFactory.getLogger(NewsTool.class);
    private static final String BASE = "https://news.google.com/rss";
    private static final String LOCALE = "hl=en-US&gl=US&ceid=US:en";
    private static final Map<String, String> SECTIONS = Map.ofEntries(
            Map.entry("world", "WORLD"), Map.entry("national", "NATION"), Map.entry("nation", "NATION"),
            Map.entry("us", "NATION"), Map.entry("business", "BUSINESS"), Map.entry("technology", "TECHNOLOGY"),
            Map.entry("tech", "TECHNOLOGY"), Map.entry("entertainment", "ENTERTAINMENT"),
            Map.entry("sports", "SPORTS"), Map.entry("sport", "SPORTS"), Map.entry("science", "SCIENCE"),
            Map.entry("health", "HEALTH"));

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Tool(name = "news_headlines", description = "Get the latest news headlines. With no topic: today's top stories. "
            + "A topic can be a section (world, national, business, technology, entertainment, sports, science, health) "
            + "or anything to search for (e.g. 'NASA', 'Philadelphia Eagles', 'New Jersey'). "
            + "Use this for questions like 'what's in the news?' or 'any news about X?'.")
    public String headlines(
            @ToolParam(description = "Section name or search terms; omit for top stories", required = false) String topic,
            @ToolParam(description = "How many headlines, 1-10 (default 5)", required = false) Integer count) {

        int n = count == null ? 5 : Math.max(1, Math.min(10, count));
        String t = topic == null ? "" : topic.strip();
        String url = feedUrl(t);
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) news-headlines")
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) {
                return "News lookup failed: Google News returned HTTP " + r.statusCode();
            }
            String title = t.isEmpty() ? "Top stories" : "Headlines: " + t;
            return format(title, r.body(), n, Instant.now());
        } catch (Exception e) {
            log.error("News lookup failed for '{}': {}", t, e.getMessage());
            return "News lookup failed: " + e.getMessage();
        }
    }

    static String feedUrl(String topic) {
        if (topic.isEmpty()) return BASE + "?" + LOCALE;
        String section = SECTIONS.get(topic.toLowerCase(Locale.ROOT));
        if (section != null) return BASE + "/headlines/section/topic/" + section + "?" + LOCALE;
        return BASE + "/search?q=" + URLEncoder.encode(topic, StandardCharsets.UTF_8) + "&" + LOCALE;
    }

    /** Turns an RSS document into a numbered list: "1. Headline (Source, 3h ago)". */
    static String format(String title, String xml, int count, Instant now) {
        Document doc = Jsoup.parse(xml, "", Parser.xmlParser());
        StringBuilder sb = new StringBuilder(title).append("\n\n");
        int i = 0;
        for (Element item : doc.select("item")) {
            if (i == count) break;
            String headline = item.selectFirst("title") == null ? "" : item.selectFirst("title").text().strip();
            if (headline.isEmpty()) continue;
            Element src = item.selectFirst("source");
            String source = src == null ? "" : src.text().strip();
            // Google appends " - Source" to each title; keep the source separately.
            if (!source.isEmpty() && headline.endsWith(" - " + source)) {
                headline = headline.substring(0, headline.length() - source.length() - 3).strip();
            }
            sb.append(++i).append(". ").append(headline);
            String age = age(item.selectFirst("pubDate"), now);
            if (!source.isEmpty() || !age.isEmpty()) {
                sb.append(" (").append(source);
                if (!source.isEmpty() && !age.isEmpty()) sb.append(", ");
                sb.append(age).append(")");
            }
            sb.append("\n");
        }
        if (i == 0) return title + "\n\nNo headlines found.";
        return sb.toString();
    }

    private static String age(Element pubDate, Instant now) {
        if (pubDate == null) return "";
        try {
            Instant t = ZonedDateTime.parse(pubDate.text().strip(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            long min = Math.max(0, Duration.between(t, now).toMinutes());
            if (min < 60) return min + "m ago";
            if (min < 48 * 60) return (min / 60) + "h ago";
            return (min / (24 * 60)) + "d ago";
        } catch (Exception e) {
            return "";
        }
    }
}
