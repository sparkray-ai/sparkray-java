package ai.sparkray;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/**
 * The service accepted a task. Acceptance is not completion.
 *
 * <p>An idempotent replay (same {@code Idempotency-Key}, same request) returns the original task
 * in this same shape; nothing is created or charged twice.
 *
 * @param taskId              the identifier to poll, and the one to persist before anything else
 * @param state               {@code QUEUED} or {@code RUNNING} for a new submission; a replay
 *                            reports the original task's current state
 * @param estimatedCost       the amount reserved (held) on acceptance; not the final charge
 * @param sourceTaskId        present when this task was created by {@link SparkRayClient#retryTask}
 * @param model               the model, when the response names it
 * @param createdAt           when the task was accepted, when the response says
 * @param pendingVerification true when the submission is being verified. The task exists: keep the
 *                            ID, keep polling, and never resubmit
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AcceptedTask(String taskId, TaskState state, BigDecimal estimatedCost, String sourceTaskId,
                           String model, Instant createdAt, boolean pendingVerification) {

    /**
     * The task this one was retried from, when it was a retry.
     *
     * @return the source task identifier, or empty when this task was not a retry
     */
    public Optional<String> sourceTask() {
        return Optional.ofNullable(sourceTaskId);
    }
}
