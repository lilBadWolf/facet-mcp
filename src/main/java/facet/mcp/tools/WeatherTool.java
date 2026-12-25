package facet.mcp.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.Set;

/**
 * Current weather and a short forecast from Open-Meteo (free, no API key).
 * Locations are resolved with Open-Meteo's geocoder, which accepts place names
 * and postal codes (a bare 5-digit number is treated as a US ZIP code).
 */
@Service
public class WeatherTool {

    private static final Logger log = LoggerFactory.getLogger(WeatherTool.class);
    private static final String GEOCODE = "https://geocoding-api.open-meteo.com/v1/search";
    private static final String FORECAST = "https://api.open-meteo.com/v1/forecast";
    private static final String AIR = "https://air-quality-api.open-meteo.com/v1/air-quality";
    /** Countries that use Fahrenheit and mph by default. */
    private static final Set<String> IMPERIAL = Set.of("US", "LR", "MM", "BS", "BZ", "KY", "PW", "FM", "MH");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Tool(name = "get_weather", description = "Get the current weather and a daily forecast for a place. "
            + "Accepts a city name (e.g. 'Paris', 'Boulder, CO') or a postal/ZIP code (e.g. '80302'). "
            + "Also gives sunrise and sunset times and the current air quality. "
            + "Use this for any question about weather, temperature, rain, wind, sunrise, sunset, air quality or the forecast.")
    public String getWeather(
            @ToolParam(description = "City name or postal/ZIP code") String location,
            @ToolParam(description = "Days of forecast, 1-7 (default 3)", required = false) Integer days,
            @ToolParam(description = "'imperial' (°F, mph) or 'metric' (°C, km/h); default is the local convention",
                    required = false) String units) {

        if (location == null || location.isBlank()) {
            return "Error: location is required";
        }
        int n = days == null ? 3 : Math.max(1, Math.min(7, days));
        try {
            JsonNode place = geocode(location.strip());
            if (place == null) {
                return "Couldn't find a place called '" + location + "'. Try a city name or postal code.";
            }
            String cc = place.path("country_code").asText("");
            boolean imperial = units == null || units.isBlank()
                    ? IMPERIAL.contains(cc)
                    : units.strip().toLowerCase().startsWith("imp");
            return forecast(place, n, imperial);
        } catch (Exception e) {
            log.error("Weather lookup failed for '{}': {}", location, e.getMessage());
            return "Weather lookup failed: " + e.getMessage();
        }
    }

    private JsonNode geocode(String q) throws Exception {
        boolean zip = q.matches("\\d{5}(-\\d{4})?");
        String name = zip ? q.substring(0, 5) : q;
        String hint = "";
        int comma = name.indexOf(',');
        if (comma > 0) {
            hint = name.substring(comma + 1).strip().toLowerCase();
            name = name.substring(0, comma).strip();
        }
        String url = GEOCODE + "?count=10&language=en&format=json&name=" + enc(name) + (zip ? "&countryCode=US" : "");
        JsonNode results = get(url).path("results");
        if (!results.isArray() || results.isEmpty()) return null;
        if (!hint.isEmpty()) {
            for (JsonNode r : results) {
                if (matches(r, hint)) return r;
            }
        }
        return results.get(0);
    }

    /** "NJ", "new jersey", "us", "france"... against the result's region and country. */
    private static boolean matches(JsonNode r, String hint) {
        String admin1 = r.path("admin1").asText("").toLowerCase();
        String country = r.path("country").asText("").toLowerCase();
        String cc = r.path("country_code").asText("").toLowerCase();
        String abbr = US_STATES.getOrDefault(hint, "");
        return admin1.equals(hint) || country.equals(hint) || cc.equals(hint)
                || (!abbr.isEmpty() && admin1.equals(abbr)) || (!admin1.isEmpty() && hint.contains(admin1));
    }

    private String forecast(JsonNode place, int days, boolean imperial) throws Exception {
        String url = FORECAST + "?latitude=" + place.path("latitude").asDouble()
                + "&longitude=" + place.path("longitude").asDouble()
                + "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,precipitation"
                + "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,wind_speed_10m_max,sunrise,sunset"
                + "&forecast_days=" + days + "&timezone=auto"
                + (imperial ? "&temperature_unit=fahrenheit&wind_speed_unit=mph&precipitation_unit=inch" : "");
        JsonNode f = get(url);
        String t = imperial ? "°F" : "°C";
        String w = imperial ? " mph" : " km/h";

        StringBuilder sb = new StringBuilder();
        sb.append("Weather for ").append(label(place)).append("\n\n");
        JsonNode c = f.path("current");
        sb.append("Now (").append(c.path("time").asText().replace('T', ' ')).append(" local): ")
                .append(describe(c.path("weather_code").asInt())).append(", ")
                .append(round(c.path("temperature_2m"))).append(t)
                .append(" (feels like ").append(round(c.path("apparent_temperature"))).append(t).append("), humidity ")
                .append(round(c.path("relative_humidity_2m"))).append("%, wind ")
                .append(round(c.path("wind_speed_10m"))).append(w).append("\n");
        String air = airQuality(place, imperial);
        if (!air.isEmpty()) sb.append("Air quality: ").append(air).append("\n");
        sb.append("\n");

        JsonNode d = f.path("daily");
        sb.append("Forecast:\n");
        for (int i = 0; i < d.path("time").size(); i++) {
            LocalDate day = LocalDate.parse(d.path("time").get(i).asText());
            String name = i == 0 ? "Today" : i == 1 ? "Tomorrow" : day.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.US);
            sb.append("- ").append(name).append(" (").append(day).append("): ")
                    .append(describe(d.path("weather_code").get(i).asInt())).append(", high ")
                    .append(round(d.path("temperature_2m_max").get(i))).append(t).append(", low ")
                    .append(round(d.path("temperature_2m_min").get(i))).append(t);
            JsonNode p = d.path("precipitation_probability_max").get(i);
            if (p != null && !p.isNull()) sb.append(", ").append(p.asInt()).append("% chance of precipitation");
            sb.append(", wind up to ").append(round(d.path("wind_speed_10m_max").get(i))).append(w);
            String rise = clock(d.path("sunrise").get(i));
            String set = clock(d.path("sunset").get(i));
            if (!rise.isEmpty() && !set.isEmpty()) sb.append(", sunrise ").append(rise).append(", sunset ").append(set);
            sb.append("\n");
        }
        return sb.toString();
    }

    /** Current air quality: US AQI where imperial units are used, European AQI elsewhere. Best effort. */
    private String airQuality(JsonNode place, boolean us) {
        String index = us ? "us_aqi" : "european_aqi";
        try {
            JsonNode v = get(AIR + "?latitude=" + place.path("latitude").asDouble()
                    + "&longitude=" + place.path("longitude").asDouble()
                    + "&current=" + index + "&timezone=auto").path("current").path(index);
            if (!v.isNumber()) return "";
            int aqi = (int) Math.round(v.asDouble());
            return aqi + " (" + aqiLabel(aqi, us) + ", " + (us ? "US AQI" : "European AQI") + ")";
        } catch (Exception e) {
            log.warn("Air-quality lookup failed: {}", e.getMessage());
            return "";
        }
    }

    static String aqiLabel(int aqi, boolean us) {
        if (us) {
            return aqi <= 50 ? "good" : aqi <= 100 ? "moderate" : aqi <= 150 ? "unhealthy for sensitive groups"
                    : aqi <= 200 ? "unhealthy" : aqi <= 300 ? "very unhealthy" : "hazardous";
        }
        return aqi <= 20 ? "good" : aqi <= 40 ? "fair" : aqi <= 60 ? "moderate" : aqi <= 80 ? "poor"
                : aqi <= 100 ? "very poor" : "extremely poor";
    }

    /** "2026-12-17T07:14" → "7:14 AM" (local time at the place). */
    static String clock(JsonNode n) {
        if (n == null || n.isNull()) return "";
        try {
            return java.time.LocalDateTime.parse(n.asText())
                    .format(java.time.format.DateTimeFormatter.ofPattern("h:mm a", Locale.US));
        } catch (Exception e) {
            return "";
        }
    }

    private static String label(JsonNode p) {
        StringBuilder s = new StringBuilder(p.path("name").asText());
        String a = p.path("admin1").asText("");
        if (!a.isEmpty() && !a.equals(p.path("name").asText())) s.append(", ").append(a);
        String c = p.path("country").asText("");
        if (!c.isEmpty()) s.append(", ").append(c);
        return s.toString();
    }

    private JsonNode get(String url) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IllegalStateException("Open-Meteo returned HTTP " + r.statusCode());
        }
        return json.readTree(r.body());
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static long round(JsonNode n) {
        return n == null || n.isNull() ? 0 : Math.round(n.asDouble());
    }

    /** WMO weather interpretation codes. */
    static String describe(int code) {
        return switch (code) {
            case 0 -> "clear sky";
            case 1 -> "mainly clear";
            case 2 -> "partly cloudy";
            case 3 -> "overcast";
            case 45, 48 -> "fog";
            case 51, 53, 55 -> "drizzle";
            case 56, 57 -> "freezing drizzle";
            case 61 -> "light rain";
            case 63 -> "rain";
            case 65 -> "heavy rain";
            case 66, 67 -> "freezing rain";
            case 71 -> "light snow";
            case 73 -> "snow";
            case 75 -> "heavy snow";
            case 77 -> "snow grains";
            case 80, 81 -> "rain showers";
            case 82 -> "violent rain showers";
            case 85, 86 -> "snow showers";
            case 95 -> "thunderstorm";
            case 96, 99 -> "thunderstorm with hail";
            default -> "unknown conditions";
        };
    }

    private static final java.util.Map<String, String> US_STATES = java.util.Map.ofEntries(
            java.util.Map.entry("al", "alabama"), java.util.Map.entry("ak", "alaska"), java.util.Map.entry("az", "arizona"),
            java.util.Map.entry("ar", "arkansas"), java.util.Map.entry("ca", "california"), java.util.Map.entry("co", "colorado"),
            java.util.Map.entry("ct", "connecticut"), java.util.Map.entry("de", "delaware"), java.util.Map.entry("fl", "florida"),
            java.util.Map.entry("ga", "georgia"), java.util.Map.entry("hi", "hawaii"), java.util.Map.entry("id", "idaho"),
            java.util.Map.entry("il", "illinois"), java.util.Map.entry("in", "indiana"), java.util.Map.entry("ia", "iowa"),
            java.util.Map.entry("ks", "kansas"), java.util.Map.entry("ky", "kentucky"), java.util.Map.entry("la", "louisiana"),
            java.util.Map.entry("me", "maine"), java.util.Map.entry("md", "maryland"), java.util.Map.entry("ma", "massachusetts"),
            java.util.Map.entry("mi", "michigan"), java.util.Map.entry("mn", "minnesota"), java.util.Map.entry("ms", "mississippi"),
            java.util.Map.entry("mo", "missouri"), java.util.Map.entry("mt", "montana"), java.util.Map.entry("ne", "nebraska"),
            java.util.Map.entry("nv", "nevada"), java.util.Map.entry("nh", "new hampshire"), java.util.Map.entry("nj", "new jersey"),
            java.util.Map.entry("nm", "new mexico"), java.util.Map.entry("ny", "new york"), java.util.Map.entry("nc", "north carolina"),
            java.util.Map.entry("nd", "north dakota"), java.util.Map.entry("oh", "ohio"), java.util.Map.entry("ok", "oklahoma"),
            java.util.Map.entry("or", "oregon"), java.util.Map.entry("pa", "pennsylvania"), java.util.Map.entry("ri", "rhode island"),
            java.util.Map.entry("sc", "south carolina"), java.util.Map.entry("sd", "south dakota"), java.util.Map.entry("tn", "tennessee"),
            java.util.Map.entry("tx", "texas"), java.util.Map.entry("ut", "utah"), java.util.Map.entry("vt", "vermont"),
            java.util.Map.entry("va", "virginia"), java.util.Map.entry("wa", "washington"), java.util.Map.entry("wv", "west virginia"),
            java.util.Map.entry("wi", "wisconsin"), java.util.Map.entry("wy", "wyoming"), java.util.Map.entry("dc", "district of columbia"));
}
