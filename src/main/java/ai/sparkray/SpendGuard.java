package ai.sparkray;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * The spend guard: decides, from a quote, whether a paid task may be created.
 *
 * <p>All money is {@link BigDecimal}; no binary floating point is involved in any comparison.
 * The rules are the same in every SparkRay SDK:
 *
 * <ol>
 *   <li>A quote is usable only when {@code amountUsd} (or, when that is absent or empty,
 *       {@code amount}) parses as a decimal greater than zero. Anything else means there is no
 *       price, and the guard fails closed: nothing is created. A missing amount is never read as
 *       zero.</li>
 *   <li>The worst case is {@code max(amountUsd, maxAmountUsd)} when {@code maxAmountUsd} parses,
 *       otherwise {@code amountUsd}.</li>
 *   <li>With a ceiling, a worst case above it is refused.</li>
 *   <li>A guarded create sends {@code expectedCost} = the quoted amount exactly as quoted, so the
 *       service refuses with 409 instead of reserving more; that 409 is
 *       {@link SparkRayErrorKind#PRICE_CHANGED} and is never resubmitted at a higher price.</li>
 * </ol>
 */
public final class SpendGuard {

    private SpendGuard() {
    }

    /**
     * Parses a decimal USD amount as the API sends it.
     *
     * @param value a decimal string such as {@code "0.050000000"}; may be null
     * @return the amount, or {@code null} when the value is null, blank or not a decimal number
     */
    public static BigDecimal parseUsd(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(text);
        } catch (NumberFormatException notADecimal) {
            return null;
        }
    }

    /**
     * Applies the guard to a quote without a ceiling: only rule 1 (a usable price) is enforced.
     *
     * @param quote the quote to check
     * @return the checked quote
     * @throws NullPointerException         when {@code quote} is null
     * @throws SparkRaySpendGuardException  with {@link SparkRayErrorKind#QUOTE_UNUSABLE} when the
     *                                      quote carries no usable price
     */
    public static QuoteCheck check(TaskQuote quote) {
        return check(quote, null);
    }

    /**
     * Applies the guard to a quote.
     *
     * @param quote      the quote to check
     * @param maxCostUsd the ceiling for the worst case, or {@code null} for none
     * @return the checked quote; send {@link QuoteCheck#expectedCost()} as the create's
     *         {@code expectedCost}
     * @throws NullPointerException         when {@code quote} is null
     * @throws IllegalArgumentException     when {@code maxCostUsd} is zero or negative
     * @throws SparkRaySpendGuardException  with {@link SparkRayErrorKind#QUOTE_UNUSABLE} when the
     *                                      quote carries no usable price, or
     *                                      {@link SparkRayErrorKind#BUDGET_EXCEEDED} when the worst
     *                                      case is above {@code maxCostUsd}
     */
    public static QuoteCheck check(TaskQuote quote, BigDecimal maxCostUsd) {
        Objects.requireNonNull(quote, "quote");
        BigDecimal ceiling = maxCostUsd == null ? null : requirePositive(maxCostUsd, "maxCostUsd");
        String raw = quote.amountUsd();
        if (raw == null || raw.isEmpty()) {
            raw = quote.amount();
        }
        BigDecimal amount = parseUsd(raw);
        if (amount == null) {
            throw new SparkRaySpendGuardException("the quote carries no usable amount ("
                    + (raw == null ? "none" : "\"" + raw + "\"") + "); refusing to spend",
                    SparkRayErrorKind.QUOTE_UNUSABLE, quote, null, ceiling);
        }
        if (amount.signum() <= 0) {
            throw new SparkRaySpendGuardException("the quoted amount \"" + raw
                    + "\" is not above zero; refusing to spend", SparkRayErrorKind.QUOTE_UNUSABLE, quote, null, ceiling);
        }
        BigDecimal worst = amount;
        BigDecimal maxAmount = parseUsd(quote.maxAmountUsd());
        if (maxAmount != null && maxAmount.compareTo(worst) > 0) {
            worst = maxAmount;
        }
        if (ceiling != null && worst.compareTo(ceiling) > 0) {
            throw new SparkRaySpendGuardException("the worst case of " + worst.toPlainString()
                    + " USD is above maxCostUsd " + ceiling.toPlainString() + " USD; nothing was created",
                    SparkRayErrorKind.BUDGET_EXCEEDED, quote, worst, ceiling);
        }
        return new QuoteCheck(amount, worst, raw.trim(), ceiling, quote);
    }

    static BigDecimal requirePositive(BigDecimal value, String label) {
        Objects.requireNonNull(value, label);
        if (value.signum() <= 0) {
            throw new IllegalArgumentException(label + " must be a positive USD amount, got " + value.toPlainString());
        }
        return value;
    }
}
