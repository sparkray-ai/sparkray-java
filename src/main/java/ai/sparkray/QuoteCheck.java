package ai.sparkray;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * A quote that passed the spend guard; see {@link SpendGuard#check(TaskQuote, BigDecimal)}.
 *
 * @param amountUsd    the quoted amount, greater than zero
 * @param worstCaseUsd {@code max(amountUsd, maxAmountUsd)} when the quote carries a parseable
 *                     {@code maxAmountUsd}, otherwise {@code amountUsd}
 * @param expectedCost the quoted amount exactly as the service sent it. A guarded create sends it
 *                     as {@code expectedCost}, so the service refuses (409) rather than reserving
 *                     more
 * @param maxCostUsd   the caller's ceiling, or {@code null} when none was given
 * @param quote        the quote that was checked
 */
public record QuoteCheck(BigDecimal amountUsd, BigDecimal worstCaseUsd, String expectedCost, BigDecimal maxCostUsd,
                         TaskQuote quote) {

    /**
     * The caller's ceiling, when one was given.
     *
     * @return the ceiling, or empty when none was given
     */
    public Optional<BigDecimal> ceiling() {
        return Optional.ofNullable(maxCostUsd);
    }
}
