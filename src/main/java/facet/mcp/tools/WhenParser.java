package facet.mcp.tools;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the way people say a time into a moment: "in 20 minutes", "in an hour and a half",
 * "6pm", "at 6:30", "tomorrow at 9am", "friday at noon", "next tuesday", "tonight at 8",
 * or an ISO date-time. Always returns a time after {@code now}.
 */
public final class WhenParser {

    private static final Map<String, Integer> NUMBERS = Map.ofEntries(
            Map.entry("a", 1), Map.entry("an", 1), Map.entry("one", 1), Map.entry("two", 2), Map.entry("three", 3),
            Map.entry("four", 4), Map.entry("five", 5), Map.entry("six", 6), Map.entry("seven", 7),
            Map.entry("eight", 8), Map.entry("nine", 9), Map.entry("ten", 10), Map.entry("eleven", 11),
            Map.entry("twelve", 12), Map.entry("fifteen", 15), Map.entry("twenty", 20), Map.entry("thirty", 30),
            Map.entry("forty", 40), Map.entry("forty-five", 45), Map.entry("fifty", 50), Map.entry("ninety", 90),
            Map.entry("couple", 2), Map.entry("few", 3));
    private static final Pattern AMOUNT = Pattern.compile(
            "(\\d+(?:\\.\\d+)?|a couple of|a few|an?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve"
                    + "|fifteen|twenty|thirty|forty-five|forty|fifty|ninety)\\s*"
                    + "(seconds?|secs?|minutes?|mins?|hours?|hrs?|days?|weeks?)(\\s+and\\s+a\\s+half)?");
    private static final Pattern CLOCK = Pattern.compile("\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?\\b");
    private static final Map<String, DayOfWeek> DAYS = Map.of(
            "monday", DayOfWeek.MONDAY, "tuesday", DayOfWeek.TUESDAY, "wednesday", DayOfWeek.WEDNESDAY,
            "thursday", DayOfWeek.THURSDAY, "friday", DayOfWeek.FRIDAY, "saturday", DayOfWeek.SATURDAY,
            "sunday", DayOfWeek.SUNDAY);

    private WhenParser() {}

    public static ZonedDateTime parse(String when, ZonedDateTime now) {
        if (when == null || when.isBlank()) throw new IllegalArgumentException("Say when, e.g. 'in 20 minutes' or '6pm'.");
        String s = when.toLowerCase(Locale.ROOT).strip()
                .replace("a.m.", "am").replace("p.m.", "pm").replace("o'clock", "").replace("o’clock", "")
                .replaceAll("[,]", " ").replaceAll("\\s+", " ").strip();
        ZonedDateTime t = iso(s, now);
        if (t == null) t = relative(s, now);
        if (t == null) t = calendar(s, now);
        if (t == null) throw new IllegalArgumentException("I couldn't work out when '" + when.strip()
                + "' is. Try 'in 20 minutes', '6pm', 'tomorrow at 9am' or '2026-12-24 08:00'.");
        if (!t.isAfter(now)) throw new IllegalArgumentException("That time (" + t.toLocalDateTime() + ") has already passed.");
        return t;
    }

    private static ZonedDateTime iso(String s, ZonedDateTime now) {
        String x = s.replaceFirst("^(at|on) ", "");
        if (!x.matches("\\d{4}-\\d{2}-\\d{2}.*")) return null;
        try {
            return OffsetDateTime.parse(x.replace(' ', 'T').toUpperCase(Locale.ROOT)).atZoneSameInstant(now.getZone());
        } catch (DateTimeParseException ignored) {
            // no offset
        }
        for (String f : new String[]{"yyyy-MM-dd'T'HH:mm[:ss]", "yyyy-MM-dd HH:mm[:ss]"}) {
            try {
                return LocalDateTime.parse(x.toUpperCase(Locale.ROOT).replace("T", "T"),
                        DateTimeFormatter.ofPattern(f)).atZone(now.getZone());
            } catch (DateTimeParseException ignored) {
                // next
            }
        }
        try {
            return LocalDate.parse(x.substring(0, 10)).atTime(9, 0).atZone(now.getZone());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static ZonedDateTime relative(String s, ZonedDateTime now) {
        if (!s.startsWith("in ")) return null;
        String rest = s.substring(3).strip();
        if (rest.equals("half an hour") || rest.equals("a half hour")) return now.plusMinutes(30);
        if (rest.matches("(a )?quarter of an hour|a quarter hour")) return now.plusMinutes(15);
        Duration total = Duration.ZERO;
        Matcher m = AMOUNT.matcher(rest);
        boolean any = false;
        while (m.find()) {
            any = true;
            String a = m.group(1);
            double n = a.matches("\\d+(\\.\\d+)?") ? Double.parseDouble(a)
                    : NUMBERS.getOrDefault(a.replace("a couple of", "couple").replace("a few", "few"), 1);
            if (m.group(3) != null) n += 0.5;
            long unit = switch (m.group(2).replaceAll("s$", "")) {
                case "second", "sec" -> 1;
                case "minute", "min" -> 60;
                case "hour", "hr" -> 3600;
                case "day" -> 86400;
                default -> 604800;   // week
            };
            total = total.plusSeconds(Math.round(n * unit));
        }
        return any && !total.isZero() ? now.plus(total) : null;
    }

    private static ZonedDateTime calendar(String s, ZonedDateTime now) {
        LocalDate today = now.toLocalDate();
        LocalDate day = null;
        boolean strictlyLater = false;
        String part = null;   // morning / afternoon / evening / night
        if (s.contains("tomorrow")) day = today.plusDays(1);
        else if (s.contains("today")) day = today;
        if (s.contains("tonight") || s.contains("this evening")) { day = day == null ? today : day; part = "evening"; }
        else if (s.contains("this afternoon")) { day = day == null ? today : day; part = "afternoon"; }
        else if (s.contains("this morning")) { day = day == null ? today : day; part = "morning"; }
        else if (s.contains("morning")) part = "morning";
        else if (s.contains("afternoon")) part = "afternoon";
        else if (s.contains("evening") || s.contains("night")) part = "evening";
        for (Map.Entry<String, DayOfWeek> e : DAYS.entrySet()) {
            if (s.matches(".*\\b" + e.getKey() + "\\b.*")) {
                int diff = (e.getValue().getValue() - today.getDayOfWeek().getValue() + 7) % 7;
                boolean next = s.contains("next " + e.getKey());
                if (diff == 0 && next) diff = 7;
                day = today.plusDays(diff);
                strictlyLater = diff == 0;   // "friday" said on a Friday: today if the time is still ahead
            }
        }

        LocalTime time = null;
        boolean ampm = false;
        if (s.matches(".*\\bnoon\\b.*") || s.matches(".*\\bmidday\\b.*")) { time = LocalTime.NOON; ampm = true; }
        else if (s.matches(".*\\bmidnight\\b.*")) { time = LocalTime.MIDNIGHT; ampm = true; }
        else {
            Matcher m = CLOCK.matcher(s.replaceAll("\\b\\d{4}\\b", " "));
            while (m.find()) {
                int h = Integer.parseInt(m.group(1));
                int min = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
                if (h > 23 || min > 59) continue;
                if (m.group(3) == null && m.group(2) == null && !s.matches(".*\\b(at|by|around)\\s+" + h + "\\b.*")
                        && day == null && part == null && !s.strip().equals(m.group(0).strip())) continue;
                if (m.group(3) != null) {
                    if (h > 12 || h == 0) continue;
                    h = h % 12 + (m.group(3).equals("pm") ? 12 : 0);
                    ampm = true;
                } else if (h > 12) {
                    ampm = true;
                }
                time = LocalTime.of(h, min);
                break;
            }
        }
        if (time == null && day == null && part == null) return null;

        if (time == null) {
            time = switch (part == null ? "" : part) {
                case "afternoon" -> LocalTime.of(15, 0);
                case "evening" -> LocalTime.of(19, 0);
                default -> LocalTime.of(9, 0);
            };
            ampm = true;
        }
        if (!ampm && time.getHour() < 12) {
            if ("evening".equals(part) || "afternoon".equals(part)) time = time.plusHours(12);
            else if (!"morning".equals(part) && day == null) {
                // "at 6" with no day: the next 6 o'clock, morning or evening
                ZonedDateTime am = today.atTime(time).atZone(now.getZone());
                if (!am.isAfter(now)) {
                    ZonedDateTime pm = am.plusHours(12);
                    return pm.isAfter(now) ? pm : am.plusDays(1);
                }
                return am;
            } else if (!"morning".equals(part) && time.getHour() < 7) {
                time = time.plusHours(12);     // "tomorrow at 5" means 5pm
            }
        }
        if (midnightRolls(time, s)) day = (day == null ? today : day).plusDays(1);
        if (day == null) {
            ZonedDateTime t = today.atTime(time).atZone(now.getZone());
            return t.isAfter(now) ? t : t.plusDays(1);
        }
        ZonedDateTime t = day.atTime(time).atZone(now.getZone());
        if (strictlyLater && !t.isAfter(now)) t = t.plusDays(7);
        return t;
    }

    private static boolean midnightRolls(LocalTime time, String s) {
        return time.equals(LocalTime.MIDNIGHT) && s.contains("midnight");
    }
}
