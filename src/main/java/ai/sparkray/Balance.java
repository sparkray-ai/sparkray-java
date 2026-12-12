package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

/**
 * The account's USD balance.
 *
 * <p>Free to read with a key that has the {@code read_balance} permission, and scoped to the
 * account rather than to the API key: every key on the account draws on the same funds.
 *
 * <p><b>A positive balance does not mean the next task will be admitted.</b> The authoritative
 * answer for one exact request is {@link SparkRayClient#quote}, which prices it without reserving
 * anything.
 *
 * @param balance   the spendable balance in USD; the same value as {@code available}
 * @param available the spendable balance in USD
 * @param held      USD reserved by accepted tasks that have not settled yet; already spoken for
 * @param currency  always {@code USD}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Balance(BigDecimal balance, BigDecimal available, BigDecimal held, String currency) {
}
