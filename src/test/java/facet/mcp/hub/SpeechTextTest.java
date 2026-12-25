package facet.mcp.hub;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SpeechTextTest {

    @Test
    void removesFramesAndRules() {
        String moon = "Moon Phase Calculator\n════════════════════\n\nDate: 2026-12-17\n\n"
                + "┌──────────────────────────────────────┐\n│  Phase:          First Quarter      │\n"
                + "│  Illumination:   59.8%              │\n├──────────────────────────────────────┤\n"
                + "│  Next Full Moon: 2026-12-24         │\n└──────────────────────────────────────┘\n";
        assertThat(SpeechText.clean(moon)).isEqualTo("Moon Phase Calculator\n\nDate: 2026-12-17\n\n"
                + "Phase: First Quarter\nIllumination: 59.8%\n\nNext Full Moon: 2026-12-24");
    }

    @Test
    void unwrapsJsonWrappedText() {
        assertThat(SpeechText.clean("\"Moon Phase\\n═══\\n│  Phase:   Full │\"")).isEqualTo("Moon Phase\n\nPhase: Full");
        assertThat(SpeechText.clean("{\"result\": \"Live Context:\\n- names: Angel\"}")).isEqualTo("Live Context:\n- names: Angel");
        assertThat(SpeechText.clean("{\"result\": 1}")).isEqualTo("{\"result\": 1}");
        assertThat(SpeechText.clean("\"not \\x json\"")).isEqualTo("\"not \\x json\"");
    }

    @Test
    void leavesPlainTextAlone() {
        String s = "50.00 EUR = 53.52 USD\nRate: 1 EUR = 1.0704 USD";
        assertThat(SpeechText.clean(s)).isEqualTo(s);
        assertThat(SpeechText.clean("- a\n- b")).isEqualTo("- a\n- b");
        assertThat(SpeechText.clean("")).isEmpty();
        assertThat(SpeechText.clean((String) null)).isNull();
    }
}
