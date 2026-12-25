package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WhenParserTest {

    // Thursday 2026-12-17, 2:00 PM in New York
    private static final ZonedDateTime NOW = ZonedDateTime.of(2026, 12, 17, 14, 0, 0, 0, ZoneId.of("America/New_York"));

    private static String at(String when) {
        return WhenParser.parse(when, NOW).toLocalDateTime().toString();
    }

    @Test
    void delays() {
        assertThat(at("in 20 minutes")).isEqualTo("2026-12-17T14:20");
        assertThat(at("in 2 hours")).isEqualTo("2026-12-17T16:00");
        assertThat(at("in an hour")).isEqualTo("2026-12-17T15:00");
        assertThat(at("in half an hour")).isEqualTo("2026-12-17T14:30");
        assertThat(at("in an hour and a half")).isEqualTo("2026-12-17T15:30");
        assertThat(at("in 1 hour 15 minutes")).isEqualTo("2026-12-17T15:15");
        assertThat(at("in ten minutes")).isEqualTo("2026-12-17T14:10");
        assertThat(at("in 90 seconds")).isEqualTo("2026-12-17T14:01:30");
        assertThat(at("in 3 days")).isEqualTo("2026-12-20T14:00");
    }

    @Test
    void clockTimes() {
        assertThat(at("6pm")).isEqualTo("2026-12-17T18:00");
        assertThat(at("at 6:30 pm")).isEqualTo("2026-12-17T18:30");
        assertThat(at("18:30")).isEqualTo("2026-12-17T18:30");
        assertThat(at("at 6")).isEqualTo("2026-12-17T18:00");        // the next 6 o'clock
        assertThat(at("at 1")).isEqualTo("2026-12-18T01:00");        // 1pm has passed, so 1am
        assertThat(at("9am")).isEqualTo("2026-12-18T09:00");         // passed today: tomorrow
        assertThat(at("noon")).isEqualTo("2026-12-18T12:00");
        assertThat(at("midnight")).isEqualTo("2026-12-18T00:00");
        assertThat(at("6 p.m.")).isEqualTo("2026-12-17T18:00");
    }

    @Test
    void days() {
        assertThat(at("tomorrow at 9am")).isEqualTo("2026-12-18T09:00");
        assertThat(at("tomorrow")).isEqualTo("2026-12-18T09:00");
        assertThat(at("tomorrow at 5")).isEqualTo("2026-12-18T17:00");
        assertThat(at("tonight at 8")).isEqualTo("2026-12-17T20:00");
        assertThat(at("this evening")).isEqualTo("2026-12-17T19:00");
        assertThat(at("friday at noon")).isEqualTo("2026-12-18T12:00");
        assertThat(at("monday")).isEqualTo("2026-12-21T09:00");
        assertThat(at("thursday at 5pm")).isEqualTo("2026-12-17T17:00");   // today, still ahead
        assertThat(at("thursday at 9am")).isEqualTo("2026-12-24T09:00");   // today, passed: next week
        assertThat(at("next thursday")).isEqualTo("2026-12-24T09:00");
        assertThat(at("saturday morning")).isEqualTo("2026-12-19T09:00");
    }

    @Test
    void isoDates() {
        assertThat(at("2026-12-24 08:00")).isEqualTo("2026-12-24T08:00");
        assertThat(at("2026-12-24T08:00")).isEqualTo("2026-12-24T08:00");
        assertThat(at("2026-12-24")).isEqualTo("2026-12-24T09:00");
        assertThat(at("2026-12-24T13:00:00Z")).isEqualTo("2026-12-24T08:00");
    }

    @Test
    void rejectsNonsenseAndThePast() {
        assertThatThrownBy(() -> at("whenever")).hasMessageContaining("couldn't work out");
        assertThatThrownBy(() -> at("2026-12-01 08:00")).hasMessageContaining("already passed");
        assertThatThrownBy(() -> at("")).isInstanceOf(IllegalArgumentException.class);
    }
}
