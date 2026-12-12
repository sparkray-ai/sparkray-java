package ai.sparkray;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;

/**
 * A verified webhook delivery.
 *
 * <p>Events are {@code task.succeeded}, {@code task.failed} (which covers failed, expired and
 * canceled: read the state) and {@code webhook.test}. A delivery is a hint: re-read
 * {@link SparkRayClient#getTask(String)} for the authoritative record. Re-delivering a
 * notification never re-runs or re-bills a task.
 *
 * @param event      the body's {@code event}, or {@code null} when absent
 * @param deliveryId the {@code X-SparkRay-Delivery} header, or {@code null} when absent
 * @param taskId     the task the event concerns, or {@code null} for {@code webhook.test}
 * @param taskRecord the task fields of a task event, read with the same names as a task record;
 *                   {@code null} for {@code webhook.test}
 * @param body       the parsed body, for any field this release does not map
 */
public record WebhookDelivery(String event, String deliveryId, String taskId, TaskRecord taskRecord, JsonNode body) {

    /**
     * The task fields of a task event.
     *
     * @return the event's task fields, or empty for {@code webhook.test}
     */
    public Optional<TaskRecord> task() {
        return Optional.ofNullable(taskRecord);
    }

    /**
     * The delivery identifier to deduplicate on. Deliveries may be retried, so receivers must be
     * idempotent.
     *
     * @return the {@code X-SparkRay-Delivery} value, or empty when the header was absent
     */
    public Optional<String> delivery() {
        return Optional.ofNullable(deliveryId);
    }

    /**
     * Whether this is the {@code webhook.test} event sent to check an endpoint.
     *
     * @return true for {@code webhook.test}
     */
    public boolean test() {
        return "webhook.test".equals(event);
    }
}
