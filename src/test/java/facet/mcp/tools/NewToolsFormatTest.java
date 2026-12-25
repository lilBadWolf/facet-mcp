package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sports, Plex, article reading, the URL guard and status, without the network. */
class NewToolsFormatTest {

    private final ObjectMapper json = new ObjectMapper();

    private JsonNode j(String s) throws Exception {
        return json.readTree(s.replace('\'', '"'));
    }

    @Test
    void sportsGames() throws Exception {
        SportsTool t = new SportsTool();
        JsonNode done = j("{'name':'Colts at Eagles','date':'2026-12-14T18:00Z','competitions':[{'status':{'type':{'state':'post','completed':true,'shortDetail':'Final'}},"
                + "'competitors':[{'homeAway':'home','team':{'id':'21','shortDisplayName':'Eagles'},'score':{'value':0,'displayValue':'0'}},"
                + "{'homeAway':'away','team':{'id':'11','shortDisplayName':'Colts'},'score':{'value':27,'displayValue':'27'}}]}]}");
        assertThat(t.game(done)).isEqualTo("Colts 27, Eagles 0 (final, Mon Dec 14)");
        JsonNode live = j("{'date':'2026-12-18T01:15Z','competitions':[{'status':{'type':{'state':'in','shortDetail':'Q3 5:12'}},"
                + "'competitors':[{'homeAway':'home','team':{'shortDisplayName':'Chargers'},'score':'10'},{'homeAway':'away','team':{'shortDisplayName':'49ers'},'score':'14'}]}]}");
        assertThat(t.game(live)).isEqualTo("49ers 14, Chargers 10 (Q3 5:12)");
        JsonNode tbd = j("{'date':'2027-01-10T05:00Z','competitions':[{'status':{'type':{'state':'pre','shortDetail':'TBD'}},"
                + "'competitors':[{'homeAway':'home','team':{'shortDisplayName':'Giants'}},{'homeAway':'away','team':{'shortDisplayName':'Eagles'}}]}]}");
        assertThat(t.game(tbd)).isEqualTo("Eagles at Giants, Sun Jan 10, time TBD");
    }

    @Test
    void sportsTeamMatching() throws Exception {
        List<JsonNode> teams = new ArrayList<>();
        teams.add(j("{'id':'21','abbreviation':'PHI','displayName':'Philadelphia Eagles','shortDisplayName':'Eagles','name':'Eagles','location':'Philadelphia'}"));
        teams.add(j("{'id':'19','abbreviation':'NYG','displayName':'New York Giants','shortDisplayName':'Giants','name':'Giants','location':'New York'}"));
        assertThat(SportsTool.match(teams, "Eagles").path("id").asText()).isEqualTo("21");
        assertThat(SportsTool.match(teams, "phi").path("id").asText()).isEqualTo("21");
        assertThat(SportsTool.match(teams, "the Philadelphia Eagles").path("id").asText()).isEqualTo("21");
        assertThat(SportsTool.match(teams, "giants").path("id").asText()).isEqualTo("19");
        assertThat(SportsTool.match(teams, "Cowboys")).isNull();
    }

    @Test
    void plexItems() throws Exception {
        JsonNode c = j("{'MediaContainer':{'Metadata':["
                + "{'type':'episode','grandparentTitle':'Severance','parentIndex':2,'index':3,'title':'Who Is Alive?','viewOffset':600000,'duration':3000000},"
                + "{'type':'movie','title':'Dune: Part Two','year':2024},"
                + "{'type':'album','parentTitle':'Radiohead','title':'OK Computer'}]}}");
        assertThat(PlexTool.format("On Deck", c, 5, null, true)).isEqualTo(
                "On Deck:\n- Severance S2E3, \"Who Is Alive?\", 20% watched\n- Dune: Part Two (2024)\n- Radiohead, OK Computer (album)");
        assertThat(PlexTool.format("New", c, 5, "movies", false)).isEqualTo("New:\n- Dune: Part Two (2024)");
        assertThat(PlexTool.format("New", c, 5, "show", false)).contains("Severance").doesNotContain("Dune");
    }

    @Test
    void articleExtraction() {
        String html = "<html><head><title>Site</title><meta property='og:title' content='Big News'></head><body>"
                + "<nav><a href=/>Home</a><a href=/x>Section</a></nav><header>Logo</header>"
                + "<article><h1>Big News</h1><p>" + "First paragraph of the story with enough words to count. ".repeat(10)
                + "</p><p>" + "Second paragraph continues the story. ".repeat(4) + "</p><aside>Related: other stuff</aside></article>"
                + "<footer>Copyright</footer><script>var x=1;</script></body></html>";
        String out = ReadArticleTool.extract(html, "https://example.com/story", 3000);
        assertThat(out).startsWith("Big News\nexample.com\n\n").contains("First paragraph").contains("Second paragraph")
                .doesNotContain("Home").doesNotContain("Copyright").doesNotContain("Related").doesNotContain("var x");
        assertThat(ReadArticleTool.extract(html, "https://example.com/story", 500)).hasSizeLessThanOrEqualTo(504).endsWith("[…]");
    }

    @Test
    void urlGuardRefusesTheLan() throws Exception {
        for (String u : new String[]{"http://localhost:8282/sse", "http://192.168.1.60/", "http://10.0.0.1",
                "http://127.0.0.1", "http://homeserver.local:8080", "http://169.254.169.254/latest", "http://[::1]/",
                "http://100.100.100.100", "file:///etc/passwd", "ftp://example.com", "http://router/"}) {
            assertThatThrownBy(() -> SafeUrl.check(u)).as(u).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(SafeUrl.isPrivate(InetAddress.getByName("8.8.8.8"))).isFalse();
        assertThat(SafeUrl.isPrivate(InetAddress.getByName("fd00::1"))).isTrue();
        assertThat(SafeUrl.isPrivate(InetAddress.getByName("2606:4700::1111"))).isFalse();
    }

    @Test
    void statusSpans() {
        assertThat(SystemStatusTool.span(59)).isEqualTo("0 minutes");
        assertThat(SystemStatusTool.span(3 * 3600 + 120)).isEqualTo("3 hours 2 min");
        assertThat(SystemStatusTool.span(86400 + 3600)).isEqualTo("1 day 1 hour");
        assertThat(new SystemStatusTool(List.of()).host()).startsWith("This server: ");
    }
}
