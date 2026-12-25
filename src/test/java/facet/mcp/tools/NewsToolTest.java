package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class NewsToolTest {

    private static final String RSS = """
            <?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Top stories</title>
            <item><title>Big thing happens - The Paper</title><link>x</link>
              <pubDate>Thu, 17 Dec 2026 10:00:00 GMT</pubDate><source url="https://p.example">The Paper</source></item>
            <item><title>Second story &amp; more - Wire</title><link>y</link>
              <pubDate>Mon, 14 Dec 2026 12:00:00 GMT</pubDate><source url="https://w.example">Wire</source></item>
            <item><title>Third - Other</title><source>Other</source></item>
            </channel></rss>""";
    private static final Instant NOW = Instant.parse("2026-12-17T13:00:00Z");

    @Test
    void formatsNumberedHeadlinesWithSourceAndAge() {
        String out = NewsTool.format("Top stories", RSS, 5, NOW);
        assertThat(out).startsWith("Top stories");
        assertThat(out).contains("1. Big thing happens (The Paper, 3h ago)");
        assertThat(out).contains("2. Second story & more (Wire, 3d ago)");
        assertThat(out).contains("3. Third (Other)");
    }

    @Test
    void respectsCount() {
        String out = NewsTool.format("Top stories", RSS, 1, NOW);
        assertThat(out).contains("1. Big thing happens").doesNotContain("2.");
    }

    @Test
    void emptyFeed() {
        assertThat(NewsTool.format("X", "<rss><channel></channel></rss>", 5, NOW)).contains("No headlines found");
    }

    @Test
    void feedUrls() {
        assertThat(NewsTool.feedUrl("")).isEqualTo("https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en");
        assertThat(NewsTool.feedUrl("Sports")).contains("/headlines/section/topic/SPORTS?");
        assertThat(NewsTool.feedUrl("tech")).contains("/topic/TECHNOLOGY?");
        assertThat(NewsTool.feedUrl("Philadelphia Eagles")).contains("/search?q=Philadelphia+Eagles&");
    }
}
