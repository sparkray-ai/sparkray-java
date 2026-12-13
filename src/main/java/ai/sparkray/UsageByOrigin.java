package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;

/**
 * One origin's share of a {@link UsageReport}: where the tasks were submitted from.
 *
 * @param origin    the origin, as the service reports it; pass it back to
 *                  {@link SparkRayClient#getUsage(java.time.LocalDate, java.time.LocalDate, String, TaskState, String)}
 *                  to filter on it
 * @param calls     tasks created from it, whatever became of them
 * @param succeeded how many of them produced a result
 * @param failed    how many of them failed or expired
 * @param spend     settled charges for those tasks; unsettled holds are not counted
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UsageByOrigin(String origin, long calls, long succeeded, long failed, BigDecimal spend) {
}
