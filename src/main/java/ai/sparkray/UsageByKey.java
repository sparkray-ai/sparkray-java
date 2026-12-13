package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

/**
 * One API key's share of a {@link UsageReport}.
 *
 * @param apiKeyId  the key's identifier (never the secret itself)
 * @param calls     tasks created with it, whatever became of them
 * @param succeeded how many of them produced a result
 * @param failed    how many of them failed or expired
 * @param spend     settled charges for those tasks; unsettled holds are not counted
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UsageByKey(String apiKeyId, long calls, long succeeded, long failed, BigDecimal spend) {
}
