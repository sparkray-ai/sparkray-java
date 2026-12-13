package ai.sparkray;

/**
 * The complete answer of a text stream that ended with {@code [DONE]}.
 *
 * @param taskId the task that holds the charge, from the {@code X-SparkRay-Task-Id} response
 *               header; empty when the response carried none
 * @param text   the concatenated {@code choices[0].delta.content} of every event
 */
public record StreamedText(String taskId, String text) {
}
