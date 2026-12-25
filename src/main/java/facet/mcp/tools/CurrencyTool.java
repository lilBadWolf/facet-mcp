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
import java.util.Locale;
import java.util.Map;

/**
 * Converts money at today's exchange rate. Uses Frankfurter (European Central Bank
 * reference rates, about 30 major currencies, free, no key) and falls back to
 * open.er-api.com (160+ currencies, free, no key) for anything Frankfurter lacks.
 */
@Service
public class CurrencyTool {

    private static final Logger log = LoggerFactory.getLogger(CurrencyTool.class);
    private static final String FRANKFURTER = "https://api.frankfurter.dev/v1/latest";
    private static final String ER_API = "https://open.er-api.com/v6/latest/";

    /** Common spoken names, so "euros" or "yen" work as well as ISO codes. */
    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("dollar", "USD"), Map.entry("us dollar", "USD"), Map.entry("buck", "USD"),
            Map.entry("euro", "EUR"), Map.entry("pound", "GBP"), Map.entry("british pound", "GBP"),
            Map.entry("sterling", "GBP"), Map.entry("pound sterling", "GBP"), Map.entry("yen", "JPY"), Map.entry("japanese yen", "JPY"), Map.entry("chinese yuan", "CNY"),
            Map.entry("yuan", "CNY"), Map.entry("renminbi", "CNY"), Map.entry("rupee", "INR"),
            Map.entry("indian rupee", "INR"), Map.entry("swiss franc", "CHF"), Map.entry("franc", "CHF"),
            Map.entry("canadian dollar", "CAD"), Map.entry("australian dollar", "AUD"),
            Map.entry("new zealand dollar", "NZD"), Map.entry("mexican peso", "MXN"), Map.entry("peso", "MXN"),
            Map.entry("won", "KRW"), Map.entry("korean won", "KRW"), Map.entry("real", "BRL"), Map.entry("reais", "BRL"),
            Map.entry("brazilian real", "BRL"), Map.entry("ruble", "RUB"), Map.entry("rouble", "RUB"),
            Map.entry("krona", "SEK"), Map.entry("swedish krona", "SEK"), Map.entry("krone", "NOK"),
            Map.entry("norwegian krone", "NOK"), Map.entry("danish krone", "DKK"), Map.entry("zloty", "PLN"),
            Map.entry("lira", "TRY"), Map.entry("rand", "ZAR"), Map.entry("shekel", "ILS"),
            Map.entry("hong kong dollar", "HKD"), Map.entry("singapore dollar", "SGD"), Map.entry("baht", "THB"),
            Map.entry("dirham", "AED"), Map.entry("riyal", "SAR"), Map.entry("forint", "HUF"), Map.entry("koruna", "CZK"));

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Tool(name = "currency_convert", description = "Convert an amount of money between currencies at today's live "
            + "exchange rate. Accepts ISO codes (USD, EUR, GBP, JPY...) or common names (dollars, euros, pounds, yen). "
            + "Use this for any question about exchange rates or what an amount is worth in another currency.")
    public String convert(
            @ToolParam(description = "Amount to convert (default 1)", required = false) Double amount,
            @ToolParam(description = "Currency to convert from, e.g. 'USD' or 'euros'") String from,
            @ToolParam(description = "Currency to convert to, e.g. 'JPY' or 'pounds'") String to) {

        double amt = amount == null ? 1 : amount;
        String f = code(from);
        String t = code(to);
        if (f == null) return "Error: unknown currency '" + from + "'. Use a 3-letter code such as USD or EUR.";
        if (t == null) return "Error: unknown currency '" + to + "'. Use a 3-letter code such as USD or EUR.";
        if (f.equals(t)) return fmt(amt) + " " + f + " = " + fmt(amt) + " " + t;

        Rate rate = null;
        try {
            rate = frankfurter(f, t);
        } catch (Exception e) {
            log.warn("Frankfurter failed for {}->{}: {}", f, t, e.getMessage());
        }
        if (rate == null) {
            try {
                rate = erApi(f, t);
            } catch (Exception e) {
                log.error("Exchange-rate lookup failed for {}->{}: {}", f, t, e.getMessage());
                return "Exchange-rate lookup failed: " + e.getMessage();
            }
        }
        if (rate == null) return "No exchange rate available for " + f + " to " + t + ".";
        return describe(amt, f, t, rate);
    }

    record Rate(double value, String date, String source) {}

    static String describe(double amount, String from, String to, Rate r) {
        return fmt(amount) + " " + from + " = " + fmt(amount * r.value()) + " " + to + "\n"
                + "Rate: 1 " + from + " = " + rate(r.value()) + " " + to
                + " (" + r.source() + (r.date().isEmpty() ? "" : ", " + r.date()) + ")";
    }

    /** ISO code from a code or a spoken name; null if unrecognised. */
    static String code(String s) {
        if (s == null) return null;
        String k = s.strip().toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", "").replaceAll("\\s+", " ");
        // Names first: "yen" and "won" are three letters but aren't ISO codes.
        if (NAMES.containsKey(k)) return NAMES.get(k);
        if (k.endsWith("s") && NAMES.containsKey(k.substring(0, k.length() - 1))) {
            return NAMES.get(k.substring(0, k.length() - 1));
        }
        if (k.matches("[a-z]{3}")) return k.toUpperCase(Locale.ROOT);
        return null;
    }

    private Rate frankfurter(String from, String to) throws Exception {
        HttpResponse<String> r = get(FRANKFURTER + "?base=" + from + "&symbols=" + to);
        if (r.statusCode() != 200) return null; // unsupported currency → fall back
        JsonNode j = json.readTree(r.body());
        JsonNode v = j.path("rates").path(to);
        if (!v.isNumber()) return null;
        return new Rate(v.asDouble(), j.path("date").asText(""), "European Central Bank reference rate");
    }

    private Rate erApi(String from, String to) throws Exception {
        HttpResponse<String> r = get(ER_API + from);
        JsonNode j = json.readTree(r.body());
        if (!"success".equals(j.path("result").asText())) {
            return null;
        }
        JsonNode v = j.path("rates").path(to);
        if (!v.isNumber()) return null;
        String date = j.path("time_last_update_utc").asText("");
        if (date.length() > 16) date = date.substring(5, 16); // "17 Dec 2026"
        return new Rate(v.asDouble(), date, "ExchangeRate-API");
    }

    private HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String fmt(double v) {
        return String.format(Locale.US, "%,.2f", v);
    }

    private static String rate(double v) {
        return v >= 100 ? String.format(Locale.US, "%,.2f", v) : String.format(Locale.US, "%.4f", v);
    }
}
