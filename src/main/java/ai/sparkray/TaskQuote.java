package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The estimated price of one exact request, from {@link SparkRayClient#quote(CreateTaskRequest)}.
 *
 * <p>A quote is an estimate, not a locked price: it reserves nothing and creates nothing. Pass it
 * to {@link SpendGuard#check(TaskQuote, java.math.BigDecimal)} before a paid create, and send the
 * checked amount as {@code expectedCost} so that a price that rose in the meantime is refused
 * (409, {@link SparkRayErrorKind#PRICE_CHANGED}) instead of reserved.
 *
 * <p>Amounts are kept exactly as the service sent them (decimal USD strings), so the amount sent
 * back as {@code expectedCost} is byte-for-byte the quoted one. Read them as numbers with
 * {@link SpendGuard#parseUsd(String)}.
 *
 * @param serverTime        when the service computed the quote
 * @param model             the public model ID
 * @param amountUsd         the amount that would be reserved for this exact input
 * @param amount            the same value as {@code amountUsd} (older name)
 * @param currency          always {@code USD}
 * @param unit              the billing unit
 * @param quantity          the billable quantity, in {@code unit}
 * @param priceType         always {@code estimate}
 * @param billingMode       how the model is billed, when the service says
 * @param variant           the price tier that applies to this input, when there is one
 * @param unitPrice         the price per unit in USD, when the service says
 * @param unitAmount        the unit amount, when the service says
 * @param expectedAmountUsd the expected amount; present for some models only
 * @param maxAmountUsd      the worst-case amount; present for some models only
 * @param regularAmountUsd  the regular amount while a time-limited price applies
 * @param offerLabel        the label of a time-limited price, while one applies
 * @param offerPercent      the discount of a time-limited price, while one applies
 * @param offerEndsAt       when a time-limited price ends, while one applies
 * @param billingRoutes     the billing routes, when the service lists them
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record TaskQuote(Instant serverTime, String model, String amountUsd, String amount, String currency,
                        String unit, String quantity, String priceType, String billingMode, String variant,
                        String unitPrice, String unitAmount, String expectedAmountUsd, String maxAmountUsd,
                        String regularAmountUsd, String offerLabel, String offerPercent, Instant offerEndsAt,
                        List<String> billingRoutes) {

    public TaskQuote {
        billingRoutes = Internal.emptyIfNull(billingRoutes);
    }

    /**
     * The worst-case amount, when the quote carries one.
     *
     * @return {@code maxAmountUsd}, or empty when absent or empty
     */
    public Optional<String> maxAmount() {
        return maxAmountUsd == null || maxAmountUsd.isEmpty() ? Optional.empty() : Optional.of(maxAmountUsd);
    }
}
