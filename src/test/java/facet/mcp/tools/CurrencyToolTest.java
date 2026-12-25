package facet.mcp.tools;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CurrencyToolTest {

    @Test
    void codesAndSpokenNames() {
        assertThat(CurrencyTool.code("usd")).isEqualTo("USD");
        assertThat(CurrencyTool.code(" EUR ")).isEqualTo("EUR");
        assertThat(CurrencyTool.code("euros")).isEqualTo("EUR");
        assertThat(CurrencyTool.code("Japanese yen")).isEqualTo("JPY");
        assertThat(CurrencyTool.code("yen")).isEqualTo("JPY");
        assertThat(CurrencyTool.code("won")).isEqualTo("KRW");
        assertThat(CurrencyTool.code("British pounds")).isEqualTo("GBP");
        assertThat(CurrencyTool.code("Canadian dollars")).isEqualTo("CAD");
        assertThat(CurrencyTool.code("dollars")).isEqualTo("USD");
        assertThat(CurrencyTool.code("gold coins")).isNull();
        assertThat(CurrencyTool.code(null)).isNull();
    }

    @Test
    void sameCurrencyNeedsNoLookup() {
        assertThat(new CurrencyTool().convert(5.0, "usd", "dollars")).isEqualTo("5.00 USD = 5.00 USD");
    }

    @Test
    void unknownCurrency() {
        assertThat(new CurrencyTool().convert(5.0, "gold coins", "USD")).startsWith("Error: unknown currency");
    }

    @Test
    void describesConversion() {
        String out = CurrencyTool.describe(50, "EUR", "USD",
                new CurrencyTool.Rate(1.0704, "2026-12-16", "European Central Bank reference rate"));
        assertThat(out).isEqualTo("50.00 EUR = 53.52 USD\n"
                + "Rate: 1 EUR = 1.0704 USD (European Central Bank reference rate, 2026-12-16)");
    }

    @Test
    void largeRatesUseTwoDecimals() {
        String out = CurrencyTool.describe(1, "USD", "JPY", new CurrencyTool.Rate(151.234, "", "X"));
        assertThat(out).contains("1 USD = 151.23 JPY (X)");
    }
}
