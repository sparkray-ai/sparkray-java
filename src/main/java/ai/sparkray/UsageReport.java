package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Calls and spend of one API key over a range of UTC days ({@code GET /api/v1/usage}).
 *
 * <p><b>This is a reconciliation report, not a progress indicator.</b> {@link #totalSpend()} sums
 * settled charges only; tasks that have not settled yet appear as {@link #pendingCalls()} and
 * {@link #heldUsd()}. Calls are attributed to the day the task was created, so a past day can
 * still change while its tasks settle. Follow one task with
 * {@link SparkRayClient#waitForTerminal(String)} instead of polling this.
 *
 * <p>Scope is the calling API key.
 *
 * @param from         first day of the range, inclusive
 * @param to           last day of the range, <b>inclusive</b>
 * @param timeZone     always {@code UTC}
 * @param totalCalls   tasks created in the range
 * @param totalSpend   settled charges for those tasks
 * @param pendingCalls tasks in the range that have not settled yet
 * @param heldUsd      the reservations of those unsettled tasks
 * @param days         per-day breakdown, sparse: days with no activity are omitted
 * @param models       per-model breakdown, sparse in the same way
 * @param origins      per-origin breakdown
 * @param keys         per-key breakdown
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record UsageReport(LocalDate from, LocalDate to, String timeZone, long totalCalls, BigDecimal totalSpend,
                          long pendingCalls, BigDecimal heldUsd, List<UsageByDay> days, List<UsageByModel> models,
                          List<UsageByOrigin> origins, List<UsageByKey> keys) {

    public UsageReport {
        days = Internal.emptyIfNull(days);
        models = Internal.emptyIfNull(models);
        origins = Internal.emptyIfNull(origins);
        keys = Internal.emptyIfNull(keys);
    }
}
