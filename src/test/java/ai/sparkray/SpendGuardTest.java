package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The spend guard on its own: every rule, with decimal money and no network. */
class SpendGuardTest {

    private static final ObjectMapper MAPPER = SparkRayClient.newObjectMapper();

    private static TaskQuote quote(String amountUsd, String amount, String maxAmountUsd) throws Exception {
        StringBuilder json = new StringBuilder("{\"model\":\"m\",\"currency\":\"USD\",\"priceType\":\"estimate\"");
        if (amountUsd != null) {
            json.append(",\"amountUsd\":\"").append(amountUsd).append('"');
        }
        if (amount != null) {
            json.append(",\"amount\":\"").append(amount).append('"');
        }
        if (maxAmountUsd != null) {
            json.append(",\"maxAmountUsd\":\"").append(maxAmountUsd).append('"');
        }
        return MAPPER.readValue(json.append('}').toString(), TaskQuote.class);
    }

    @Test
    @DisplayName("parseUsd reads decimal strings and returns null for anything that is not one")
    void parseUsd() {
        assertEquals(new BigDecimal("0.050000000"), SpendGuard.parseUsd("0.050000000"));
        assertEquals(new BigDecimal("0.5"), SpendGuard.parseUsd(" 0.5 "));
        assertNull(SpendGuard.parseUsd(null));
        assertNull(SpendGuard.parseUsd(""));
        assertNull(SpendGuard.parseUsd("   "));
        assertNull(SpendGuard.parseUsd("abc"));
        assertNull(SpendGuard.parseUsd("NaN"));
        assertNull(SpendGuard.parseUsd("$1"));
    }

    @Test
    @DisplayName("a usable quote passes, and expectedCost is the amount exactly as quoted")
    void usable() throws Exception {
        QuoteCheck check = SpendGuard.check(quote("0.050000000", "0.050000000", null), new BigDecimal("0.05"));

        assertEquals("0.050000000", check.expectedCost());
        assertEquals(0, check.amountUsd().compareTo(new BigDecimal("0.05")));
        assertEquals(check.amountUsd(), check.worstCaseUsd());
        assertEquals(new BigDecimal("0.05"), check.ceiling().orElseThrow(), "a worst case equal to the ceiling passes");
    }

    @Test
    @DisplayName("amount is the fallback when amountUsd is absent or empty")
    void amountFallback() throws Exception {
        assertEquals("0.2", SpendGuard.check(quote(null, "0.2", null)).expectedCost());
        assertEquals("0.2", SpendGuard.check(quote("", "0.2", null)).expectedCost());
    }

    @Test
    @DisplayName("missing, zero, negative and malformed amounts fail closed and are never read as zero")
    void failsClosed() throws Exception {
        TaskQuote[] unusable = {
            quote(null, null, null), quote("", "", null), quote("0", "0", null),
            quote("0.000000000", null, null), quote("-0.01", null, null), quote("abc", "0.05", null),
        };
        for (TaskQuote q : unusable) {
            SparkRaySpendGuardException refused =
                    assertThrows(SparkRaySpendGuardException.class, () -> SpendGuard.check(q, new BigDecimal("100")));
            assertEquals(SparkRayErrorKind.QUOTE_UNUSABLE, refused.kind(), String.valueOf(q));
            assertTrue(refused.quote().isPresent());
        }
    }

    @Test
    @DisplayName("the worst case is max(amountUsd, maxAmountUsd), and a worst case above the ceiling is refused")
    void ceiling() throws Exception {
        QuoteCheck within = SpendGuard.check(quote("0.05", null, "0.08"), new BigDecimal("0.08"));
        assertEquals(new BigDecimal("0.08"), within.worstCaseUsd());
        assertEquals("0.05", within.expectedCost(), "expectedCost is the amount, not the worst case");

        SparkRaySpendGuardException over = assertThrows(SparkRaySpendGuardException.class,
                () -> SpendGuard.check(quote("0.05", null, "0.080000001"), new BigDecimal("0.08")));
        assertEquals(SparkRayErrorKind.BUDGET_EXCEEDED, over.kind());
        assertEquals(new BigDecimal("0.080000001"), over.worstCaseUsd().orElseThrow());
        assertEquals(new BigDecimal("0.08"), over.maxCostUsd().orElseThrow());

        assertEquals(new BigDecimal("0.05"),
                SpendGuard.check(quote("0.05", null, "garbage"), new BigDecimal("0.05")).worstCaseUsd(),
                "an unparseable maxAmountUsd leaves the amount as the worst case");
        assertEquals(new BigDecimal("0.05"),
                SpendGuard.check(quote("0.05", null, "0.01")).worstCaseUsd(),
                "a lower maxAmountUsd does not lower the worst case");
    }

    @Test
    @DisplayName("a ceiling that is zero or negative is a caller error")
    void badCeiling() throws Exception {
        TaskQuote q = quote("0.05", null, null);
        assertThrows(IllegalArgumentException.class, () -> SpendGuard.check(q, BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> SpendGuard.check(q, new BigDecimal("-1")));
        assertThrows(NullPointerException.class, () -> SpendGuard.check(null, BigDecimal.ONE));
    }
}
