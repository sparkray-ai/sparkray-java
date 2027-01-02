package ai.sparkray;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Base of the client's error taxonomy.
 *
 * <p>Sealed, so {@code switch} over it is exhaustive and a new failure category added in a
 * future release is a compile error at the call site rather than a silent fall-through.
 *
 * <p>The {@code permits} clause is written out because the subclasses live in files of their own.
 * A sealed hierarchy declared across several files has to name its members explicitly; the
 * implicit form is only available when they are nested in the same source file.
 *
 * <p>A failure of a paid call also carries what it takes to recover without paying twice:
 * {@link #taskId()} once a task exists, {@link #idempotencyKey()} from the moment a create is sent,
 * and {@link #outcomeUnknown()} when the create got no clear answer.
 */
public abstract sealed class SparkRayException extends RuntimeException
        permits SparkRayApiException, SparkRayProtocolException, SparkRayTransportException,
                SparkRayWaitTimeoutException, SparkRayUploadException, SparkRayWebhookException,
                SparkRaySpendGuardException, SparkRayTaskFailedException, SparkRayStreamException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial the accepted task this failure belongs to, or null
     */
    private String acceptedTaskId;
    /**
     * @serial the key the create was sent under, or null
     */
    private String submissionKey;
    /**
     * @serial the expectedCost the create was sent with, or null
     */
    private BigDecimal submittedExpectedCost;
    /**
     * @serial whether the create may have gone through without a clear answer
     */
    private boolean unclearOutcome;
    /**
     * @serial what to do next, appended to the message, or null
     */
    private String recovery;

    SparkRayException(String message) {
        super(message);
    }

    SparkRayException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * What kind of failure this is, the same value whichever response dialect reported it.
     *
     * @return the failure kind
     */
    public abstract SparkRayErrorKind kind();

    /**
     * The task this failure belongs to, when one was created. It is billed normally: read it with
     * {@link SparkRayClient#getTask(String)} or {@link SparkRayClient#waitForTerminal(String)}, and
     * never resubmit the request.
     *
     * <p>Every failure {@link SparkRayClient#run} raises after the task was accepted carries it, as
     * does a create whose success response could not be read but named the task.
     *
     * @return the task ID, or an empty string when no task is known
     */
    public String taskId() {
        return acceptedTaskId == null ? "" : acceptedTaskId;
    }

    /**
     * The {@code Idempotency-Key} the create was sent under, including one this client generated.
     *
     * <p>Set on failures of {@link SparkRayClient#createTask}, {@link SparkRayClient#retryTask} and
     * {@link SparkRayClient#run} from the moment the create is sent. Sending the identical request
     * under this key again never creates a second task. A failed
     * {@link SparkRayClient#enhancePrompt(EnhancePromptRequest, String)} carries its key too.
     *
     * @return the key, or an empty string when the failure does not concern a create
     */
    public String idempotencyKey() {
        return submissionKey == null ? "" : submissionKey;
    }

    /**
     * Whether the create may have gone through although this failure was raised.
     *
     * <p>True when at least one attempt ended without a clear answer: a timeout, a dropped
     * connection, an interrupt, a 408, a 5xx or an unreadable success response. It stays true when a
     * later attempt was refused, because that refusal says nothing about the earlier one. Send the
     * identical request again, {@link #expectedCost()} included, under {@link #idempotencyKey()}: the
     * service answers with the original task instead of creating a second one.
     *
     * @return true when the task may exist
     */
    public boolean outcomeUnknown() {
        return unclearOutcome;
    }

    /**
     * The {@code expectedCost} the create was sent with. It is part of the request a key belongs to,
     * so pass it to {@link CreateTaskRequest#withExpectedCost(BigDecimal)} when you send the request
     * again after {@link SparkRayClient#run}.
     *
     * @return the amount in USD, or empty when none was sent or the failure does not concern a create
     */
    public Optional<BigDecimal> expectedCost() {
        return Optional.ofNullable(submittedExpectedCost);
    }

    /**
     * What failed, followed by how to recover when a task exists or may exist.
     *
     * @return the message
     */
    @Override
    public String getMessage() {
        return recovery == null ? super.getMessage() : super.getMessage() + "; " + recovery;
    }

    /** The message without the recovery advice: what classification has to read. */
    final String originalMessage() {
        return super.getMessage();
    }

    /** What to do next when a task exists or may exist, or null when neither is the case. */
    final String recovery() {
        return recovery;
    }

    /** Marks a failure of a create that was sent; {@code taskId} may be empty. */
    final SparkRayException duringCreate(String idempotencyKey, BigDecimal expectedCost, String taskId,
                                         boolean outcomeUnknown) {
        submissionKey = idempotencyKey;
        submittedExpectedCost = expectedCost;
        unclearOutcome = outcomeUnknown;
        if (!taskId.isEmpty()) {
            acceptedTaskId = taskId;
            recovery = billedTask(taskId);
        } else if (outcomeUnknown) {
            recovery = "the task may have been created: send the identical request"
                    + (expectedCost == null ? "" : " (expectedCost " + expectedCost.toPlainString() + ")")
                    + " again with idempotency key " + idempotencyKey
                    + " to get the original task back without paying twice";
        }
        return this;
    }

    /** Marks a failure of a prompt rewrite that was sent. */
    final SparkRayException duringRewrite(String idempotencyKey, boolean outcomeUnknown) {
        submissionKey = idempotencyKey;
        unclearOutcome = outcomeUnknown;
        if (outcomeUnknown) {
            recovery = "the rewrite may have been charged: send the identical request again with idempotency key "
                    + idempotencyKey + " to get its result without paying again; a 409 means it is still running or"
                    + " failed without a charge, so if that lasts longer than a minute use a new key";
        }
        return this;
    }

    /** Marks a failure raised after the task was accepted. */
    final SparkRayException afterAcceptance(String taskId, String idempotencyKey) {
        acceptedTaskId = taskId;
        submissionKey = idempotencyKey;
        // A task that ended has nothing left to wait for.
        if (kind() != SparkRayErrorKind.TASK_FAILED) {
            recovery = billedTask(taskId);
        }
        return this;
    }

    private static String billedTask(String taskId) {
        return "task " + taskId + " was created and is billed normally: read the result with this ID, do not resubmit";
    }
}
