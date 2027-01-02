package ai.sparkray;

/**
 * What kind of failure a {@link SparkRayException} is, independent of which response dialect
 * reported it.
 *
 * <p>The service answers in two dialects: the job surface ({@code /api/v1/*}) sends an envelope
 * with a numeric {@code code}, and the unified surface ({@code /v1/*}) sends
 * {@code {"error":{"message","type","code"}}} with a string code. Both are folded into these
 * values, so a program branches on {@link SparkRayException#kind()} once instead of on two sets of
 * codes. Values marked client-side are raised by this library before any paid request is sent.
 */
public enum SparkRayErrorKind {
    /** The API key is missing, malformed, unknown, revoked or expired (401). */
    AUTHENTICATION,
    /** The key lacks the permission this route needs (403). Adding funds does not help. */
    PERMISSION,
    /** The model is not allowed for this API key (403). */
    MODEL_NOT_ALLOWED,
    /** The client IP is not allowed for this API key (403). */
    IP_NOT_ALLOWED,
    /** The balance cannot cover the reservation (402). */
    INSUFFICIENT_BALANCE,
    /** A key or workspace spend cap was reached (402). */
    SPEND_CAP_EXCEEDED,
    /** A 402 the service did not qualify further. */
    BILLING,
    /** The reservation would be higher than the {@code expectedCost} sent (409); nothing was created. */
    PRICE_CHANGED,
    /** The {@code Idempotency-Key} was already used for a different request (409). */
    IDEMPOTENCY_CONFLICT,
    /** Any other 409. */
    CONFLICT,
    /** The per-account rate limit (429). Retried automatically within the retry budget. */
    RATE_LIMIT,
    /** Too many active tasks (429). Clears only when a running task finishes; never retried. */
    CONCURRENCY_LIMIT,
    /** Unknown task, model or resource, or a task created by another key (404). */
    NOT_FOUND,
    /** The output is no longer available (410). */
    GONE,
    /** The request was rejected as invalid (400, 413). */
    INVALID_REQUEST,
    /** Pricing is temporarily unavailable (503 on a quote or create); retry later. */
    PRICING_UNAVAILABLE,
    /** A server-side failure (5xx). */
    SERVER,
    /** A service failure that matches none of the above. */
    OTHER,
    /** Client-side: the quote carried no usable price, so nothing was created. */
    QUOTE_UNUSABLE,
    /** Client-side: the quoted worst case is above the caller's ceiling, so nothing was created. */
    BUDGET_EXCEEDED,
    /** The local wait ended before the task finished; the task keeps running and carries its ID. */
    WAIT_TIMEOUT,
    /** The task ended {@code failed}, {@code expired} or {@code canceled}. */
    TASK_FAILED,
    /** A text stream reported an error inside the stream; the partial text is kept. */
    STREAM_ERROR,
    /** A text stream ended or broke off before {@code [DONE]}; the partial text and task ID are kept. */
    STREAM_INTERRUPTED,
    /** A webhook delivery failed signature or timestamp verification. */
    WEBHOOK_VERIFICATION,
    /** No usable response was obtained from the network. */
    TRANSPORT,
    /** A single request ran out of time. */
    TIMEOUT,
    /** The response was not the documented shape. */
    PROTOCOL,
    /** Writing the bytes to the presigned upload URL failed. */
    UPLOAD,
    /** The model is not available on this account, whichever key is used (403). */
    MODEL_UNAVAILABLE,
    /**
     * The account's email address is not verified (403). Blocks uploads, file imports and creating API
     * keys; running models is not affected, and changing the key does not help.
     */
    EMAIL_NOT_VERIFIED
}
