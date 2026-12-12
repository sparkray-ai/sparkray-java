package ai.sparkray;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * The spend guard refused to create a task. Raised on the client, before any paid request, so
 * nothing was created and nothing was reserved.
 *
 * <p>{@link #kind()} is {@link SparkRayErrorKind#QUOTE_UNUSABLE} when the quote carried no usable
 * price (missing, empty, malformed, zero or negative amount), and
 * {@link SparkRayErrorKind#BUDGET_EXCEEDED} when the quoted worst case is above the caller's
 * ceiling.
 */
public final class SparkRaySpendGuardException extends SparkRayException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial why the spend was refused
     */
    private final SparkRayErrorKind kind;
    private final transient TaskQuote quote;
    private final transient BigDecimal worstCaseUsd;
    private final transient BigDecimal maxCostUsd;

    SparkRaySpendGuardException(String message, SparkRayErrorKind kind, TaskQuote quote, BigDecimal worstCaseUsd,
                                BigDecimal maxCostUsd) {
        super(message);
        this.kind = kind;
        this.quote = quote;
        this.worstCaseUsd = worstCaseUsd;
        this.maxCostUsd = maxCostUsd;
    }

    /**
     * {@link SparkRayErrorKind#QUOTE_UNUSABLE} or {@link SparkRayErrorKind#BUDGET_EXCEEDED}.
     *
     * @return why the spend was refused
     */
    @Override
    public SparkRayErrorKind kind() {
        return kind;
    }

    /**
     * The quote that was refused, when one was obtained.
     *
     * @return the quote, or empty when none was obtained
     */
    public Optional<TaskQuote> quote() {
        return Optional.ofNullable(quote);
    }

    /**
     * The quoted worst case, present when the refusal is {@link SparkRayErrorKind#BUDGET_EXCEEDED}.
     *
     * @return the worst case in USD, or empty
     */
    public Optional<BigDecimal> worstCaseUsd() {
        return Optional.ofNullable(worstCaseUsd);
    }

    /**
     * The caller's ceiling, present when the refusal is {@link SparkRayErrorKind#BUDGET_EXCEEDED}.
     *
     * @return the ceiling in USD, or empty
     */
    public Optional<BigDecimal> maxCostUsd() {
        return Optional.ofNullable(maxCostUsd);
    }
}
