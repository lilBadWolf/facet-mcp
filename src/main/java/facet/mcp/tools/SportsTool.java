package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Scores, schedules and team results from ESPN's public JSON (free, no key). */
@Service
public class SportsTool {

    private static final Logger log = LoggerFactory.getLogger(SportsTool.class);
    private static final String BASE = "https://site.api.espn.com/apis/site/v2/sports/";
    static final Map<String, String> LEAGUES = Map.ofEntries(
            Map.entry("nfl", "football/nfl"), Map.entry("nba", "basketball/nba"), Map.entry("wnba", "basketball/wnba"),
            Map.entry("mlb", "baseball/mlb"), Map.entry("nhl", "hockey/nhl"), Map.entry("mls", "soccer/usa.1"),
            Map.entry("epl", "soccer/eng.1"), Map.entry("premier league", "soccer/eng.1"),
            Map.entry("ncaaf", "football/college-football"), Map.entry("college football", "football/college-football"),
            Map.entry("ncaab", "basketball/mens-college-basketball"),
            Map.entry("college basketball", "basketball/mens-college-basketball"));
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("EEE MMM d, h:mm a", Locale.US);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, JsonNode> teamLists = new ConcurrentHashMap<>();
    private final Map<String, Long> teamListsAt = new ConcurrentHashMap<>();
    private final ZoneId zone = ZoneId.systemDefault();

    @Tool(name = "sports_scores", description = "Get sports scores and schedules: today's or this week's games in a "
            + "league, or a team's latest result, next game and record. Leagues: NFL, NBA, WNBA, MLB, NHL, MLS, EPL "
            + "(Premier League), NCAAF, NCAAB. Use for 'did the Eagles win?', 'when do the Sixers play next?' or "
            + "'NFL scores'.")
    public String scores(
            @ToolParam(description = "League, e.g. 'nfl', 'nba', 'nhl', 'mlb', 'epl'") String league,
            @ToolParam(description = "A team name, nickname or abbreviation, e.g. 'Eagles' or 'PHI'; omit for the "
                    + "league's current games", required = false) String team) {
        String path = league == null ? null : LEAGUES.get(league.strip().toLowerCase(Locale.ROOT));
        if (path == null) return "Unknown league '" + league + "'. Try one of: nfl, nba, wnba, mlb, nhl, mls, epl, ncaaf, ncaab.";
        try {
            if (team == null || team.isBlank()) return scoreboard(league.strip().toUpperCase(Locale.ROOT), get(BASE + path + "/scoreboard"));
            JsonNode t = findTeam(path, team.strip());
            if (t == null) return "Couldn't find a " + league.toUpperCase(Locale.ROOT) + " team called '" + team + "'.";
            JsonNode schedule = get(BASE + path + "/teams/" + t.path("id").asText() + "/schedule");
            JsonNode board = get(BASE + path + "/scoreboard");
            return teamSummary(t, schedule, board);
        } catch (Exception e) {
            log.warn("sports_scores failed: {}", e.toString());
            return "Sports lookup failed: " + e.getMessage();
        }
    }

    String scoreboard(String league, JsonNode board) {
        JsonNode events = board.path("events");
        StringBuilder sb = new StringBuilder(league);
        if (board.path("week").has("number")) sb.append(", week ").append(board.path("week").path("number").asInt());
        sb.append("\n");
        if (events.isEmpty()) return sb.append("No games scheduled right now.").toString();
        int n = 0;
        for (JsonNode e : events) {
            if (n++ == 20) break;
            sb.append("- ").append(game(e)).append("\n");
        }
        return sb.toString().strip();
    }

    String teamSummary(JsonNode team, JsonNode schedule, JsonNode board) {
        String id = team.path("id").asText();
        String name = team.path("displayName").asText();
        StringBuilder sb = new StringBuilder(name);
        String record = schedule.path("team").path("recordSummary").asText("");
        if (!record.isEmpty()) sb.append(" (").append(record).append(")");
        sb.append("\n");
        for (JsonNode e : board.path("events")) {
            JsonNode c = e.path("competitions").path(0);
            if (c.path("status").path("type").path("state").asText().equals("in") && plays(c, id)) {
                sb.append("Playing now: ").append(game(e)).append("\n");
            }
        }
        JsonNode last = null, next = null;
        for (JsonNode e : schedule.path("events")) {
            JsonNode st = e.path("competitions").path(0).path("status").path("type");
            if (st.path("completed").asBoolean(false)) last = e;
            else if (next == null && !st.path("state").asText().equals("in")) next = e;
        }
        if (last != null) sb.append("Last game: ").append(game(last)).append("\n");
        if (next != null) sb.append("Next game: ").append(game(next)).append("\n");
        if (last == null && next == null) sb.append("No games on the schedule.\n");
        return sb.toString().strip();
    }

    private static boolean plays(JsonNode competition, String teamId) {
        for (JsonNode t : competition.path("competitors")) if (t.path("team").path("id").asText().equals(teamId)) return true;
        return false;
    }

    /** "Colts 27, Eagles 0 (final, Sun Dec 14)" / "49ers at Chargers, Thu Dec 17, 8:15 PM" / live. */
    String game(JsonNode event) {
        JsonNode c = event.path("competitions").path(0);
        JsonNode away = null, home = null;
        for (JsonNode t : c.path("competitors")) {
            if (t.path("homeAway").asText().equals("home")) home = t; else away = t;
        }
        if (home == null || away == null) return event.path("name").asText();
        String state = c.path("status").path("type").path("state").asText();
        String detail = c.path("status").path("type").path("shortDetail").asText("");
        Instant when = parseDate(event.path("date").asText());
        if (state.equals("pre")) {
            String at = detail.contains("TBD") || when == null ? (when == null ? "TBD" : DAY.format(when.atZone(zone)) + ", time TBD")
                    : WHEN.format(when.atZone(zone));
            return team(away) + " at " + team(home) + ", " + at;
        }
        String score = team(away) + " " + score(away) + ", " + team(home) + " " + score(home);
        if (state.equals("in")) return score + " (" + detail + ")";
        return score + " (final" + (when == null ? "" : ", " + DAY.format(when.atZone(zone))) + ")";
    }

    private static String team(JsonNode competitor) {
        JsonNode t = competitor.path("team");
        String s = t.path("shortDisplayName").asText("");
        return s.isEmpty() ? t.path("displayName").asText(t.path("abbreviation").asText()) : s;
    }

    private static String score(JsonNode competitor) {
        JsonNode s = competitor.path("score");
        if (s.isObject()) return s.path("displayValue").asText("0");
        return s.asText("0");
    }

    private static Instant parseDate(String s) {
        try {
            return Instant.parse(s.length() == 17 ? s.replace("Z", ":00Z") : s);
        } catch (Exception e) {
            return null;
        }
    }

    private JsonNode findTeam(String path, String q) throws Exception {
        long now = System.currentTimeMillis();
        JsonNode list = teamLists.get(path);
        if (list == null || now - teamListsAt.getOrDefault(path, 0L) > 86_400_000L) {
            list = get(BASE + path + "/teams?limit=500");
            teamLists.put(path, list);
            teamListsAt.put(path, now);
        }
        List<JsonNode> teams = new ArrayList<>();
        for (JsonNode t : list.path("sports").path(0).path("leagues").path(0).path("teams")) teams.add(t.path("team"));
        return match(teams, q);
    }

    static JsonNode match(List<JsonNode> teams, String q) {
        String s = q.toLowerCase(Locale.ROOT).replaceFirst("^the ", "").strip();
        for (JsonNode t : teams) {
            for (String f : new String[]{"abbreviation", "displayName", "shortDisplayName", "name", "nickname"}) {
                if (t.path(f).asText("").equalsIgnoreCase(s)) return t;
            }
            if ((t.path("location").asText("") + " " + t.path("name").asText("")).equalsIgnoreCase(s)) return t;
        }
        for (JsonNode t : teams) {
            String dn = t.path("displayName").asText("").toLowerCase(Locale.ROOT);
            if (dn.contains(s) || (s.length() > 3 && s.contains(t.path("name").asText("~").toLowerCase(Locale.ROOT)))) return t;
        }
        return null;
    }

    private JsonNode get(String url) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("User-Agent", "Mozilla/5.0").GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("ESPN returned HTTP " + r.statusCode());
        return json.readTree(r.body());
    }
}
