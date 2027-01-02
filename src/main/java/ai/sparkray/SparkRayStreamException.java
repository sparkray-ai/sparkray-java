package ai.sparkray;

/**
 * A text stream started and then failed: the service reported an error inside the stream, or the
 * stream ended before its {@code [DONE]} marker.
 *
 * <p>{@link #kind()} is {@link SparkRayErrorKind#STREAM_ERROR} for an {@code error} object inside a
 * {@code data:} event (or an event that is not JSON), and {@link SparkRayErrorKind#STREAM_INTERRUPTED}
 * when the stream ended or broke off without {@code [DONE]}. Either way {@link #partialText()} holds
 * the text received so far and {@link #taskId()} names the task that holds the charge.
 *
 * <p><b>A stream is never retried automatically</b>: a retry is a second paid request. Failures
 * before the stream starts are {@link SparkRayApiException}s instead.
 */
public final class SparkRayStreamException extends SparkRayException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial {@link SparkRayErrorKind#STREAM_ERROR} or {@link SparkRayErrorKind#STREAM_INTERRUPTED}
     */
    private final SparkRayErrorKind kind;

    /**
     * @serial the text received before the failure, never null
     */
    private final String partialText;

    /**
     * @serial the {@code X-SparkRay-Task-Id} of the stream, or empty when it carried none
     */
    private final String taskId;

    SparkRayStreamException(String message, SparkRayErrorKind kind, String partialText, String taskId,
                            Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.partialText = partialText == null ? "" : partialText;
        this.taskId = taskId == null ? "" : taskId;
    }

    /**
     * {@link SparkRayErrorKind#STREAM_ERROR} or {@link SparkRayErrorKind#STREAM_INTERRUPTED}.
     *
     * @return why the stream failed
     */
    @Override
    public SparkRayErrorKind kind() {
        return kind;
    }

    /**
     * The text received before the failure.
     *
     * @return the partial text, possibly empty
     */
    public String partialText() {
        return partialText;
    }

    /**
     * The task that holds the charge, from the {@code X-SparkRay-Task-Id} response header. Look it
     * up with {@link SparkRayClient#getTask(String)}; do not resend the stream to recover.
     *
     * @return the task ID, or an empty string when the response carried none
     */
    @Override
    public String taskId() {
        return taskId;
    }
}
