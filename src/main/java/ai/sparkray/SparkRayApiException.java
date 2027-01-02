package ai.sparkray;

import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * The service answered, and the answer was a failure.
 *
 * <p>Three identifiers travel together and they are not interchangeable. {@link #httpStatus()}
 * is the transport verdict, {@link #businessCode()} is the platform's own code from the
 * response envelope, and {@link #requestId()} is what support needs in order to find the
 * request. HTTP 503 alone carries three different business codes, so any client that branches
 * on status cannot tell "a dependency blinked" from "this model has no usable deployment right
 * now" from "generation failed and your money is already back".
 */
public final class SparkRayApiException extends SparkRayException {

    private static final long serialVersionUID = 1L;

    // HTTP statuses the transport may retry automatically. Retrying anything else just reproduces
    // the same failure. The rule lives in this class because transientFailure() is where it belongs
    // semantically; SparkRayClient reads the same set when it retries.
    static final Set<Integer> RETRYABLE_HTTP_STATUS = Set.of(429, 500, 502, 503, 504);

    // Retryable business codes. 50301 means "no deployment or valid price right now", a transient
    // condition that may resolve itself.
    static final Set<Integer> RETRYABLE_BUSINESS_CODES = Set.of(429, 500, 503, 50301);

    // 50302 is absent from the set above and must additionally be caught here, ahead of the HTTP
    // status: it rides on a 503, so anything looking only at the status would retry it as ordinary
    // upstream unavailability. The contract is explicit - this idempotency key has already recorded
    // the failure, reusing it only replays that failure, and a retry requires a fresh key.
    //
    // Four automatic attempts do not charge twice, but all four are doomed, and the final error
    // reads as "we retried and it still failed", burying the actual remedy: send again under a new
    // key.
    static final Set<Integer> NON_RETRYABLE_BUSINESS_CODES = Set.of(50302, 42901);

    /**
     * @serial the transport status, or 0 when no response was received
     */
    private final int httpStatus;
    /**
     * @serial the platform business code, or 0 when the body carried none
     */
    private final int businessCode;
    /**
     * @serial the correlation identifier, never null
     */
    private final String requestId;
    private final transient Duration retryAfter;
    /**
     * @serial the failure envelope's {@code data.reason}, or null when it carried none
     */
    private final String reason;

    /**
     * @serial the unified dialect's {@code error.type}, or null on the job surface
     */
    private final String errorType;

    /**
     * @serial the unified dialect's {@code error.code}, or null on the job surface
     */
    private final String errorCode;

    /**
     * @serial whether the failed request asked for a price (a quote), where a 503 means pricing
     *         is unavailable
     */
    private final boolean pricing;

    /**
     * @param message      the service's own explanation, already in the selected language
     * @param httpStatus   transport status, or 0 when no status was obtained
     * @param businessCode envelope {@code code}, or 0 when the body carried none
     * @param requestId    envelope {@code request_id}; {@code null} becomes empty
     * @param retryAfter   parsed {@code Retry-After}, or {@code null} when absent
     */
    public SparkRayApiException(String message, int httpStatus, int businessCode, String requestId,
                             Duration retryAfter) {
        this(message, httpStatus, businessCode, requestId, retryAfter, null);
    }

    /**
     * @param message      the service's own explanation, already in the selected language
     * @param httpStatus   transport status, or 0 when no status was obtained
     * @param businessCode envelope {@code code}, or 0 when the body carried none
     * @param requestId    envelope {@code request_id}; {@code null} becomes empty
     * @param retryAfter   parsed {@code Retry-After}, or {@code null} when absent
     * @param reason       envelope {@code data.reason}, or {@code null} when absent; an empty
     *                     string is treated as absent
     */
    public SparkRayApiException(String message, int httpStatus, int businessCode, String requestId,
                             Duration retryAfter, String reason) {
        this(message, httpStatus, businessCode, requestId, retryAfter, reason, null, null, false);
    }

    /**
     * A failure from either response dialect.
     *
     * @param message      the service's own explanation
     * @param httpStatus   transport status, or 0 when no status was obtained
     * @param businessCode envelope {@code code} (job surface), or 0
     * @param requestId    envelope {@code request_id} or the {@code X-SparkRay-Request-Id} header;
     *                     {@code null} becomes empty
     * @param retryAfter   parsed {@code Retry-After}, or {@code null} when absent
     * @param reason       envelope {@code data.reason}, or {@code null}
     * @param errorType    unified {@code error.type}, or {@code null}
     * @param errorCode    unified {@code error.code}, or {@code null}
     * @param pricing      whether the request was a quote
     */
    SparkRayApiException(String message, int httpStatus, int businessCode, String requestId, Duration retryAfter,
                         String reason, String errorType, String errorCode, boolean pricing) {
        super(message);
        this.httpStatus = httpStatus;
        this.businessCode = businessCode;
        this.requestId = requestId == null ? "" : requestId;
        this.retryAfter = retryAfter;
        this.reason = reason == null || reason.isEmpty() ? null : reason;
        this.errorType = errorType == null || errorType.isEmpty() ? null : errorType;
        this.errorCode = errorCode == null || errorCode.isEmpty() ? null : errorCode;
        this.pricing = pricing;
    }

    /**
     * The unified dialect's {@code error.type} ({@code /v1/*} routes), for example
     * {@code authentication_error}.
     *
     * @return the error type, or empty on the job surface
     */
    public Optional<String> errorType() {
        return Optional.ofNullable(errorType);
    }

    /**
     * The unified dialect's {@code error.code} ({@code /v1/*} routes), for example
     * {@code invalid_api_key} or {@code task_creation_failed}.
     *
     * @return the error code, or empty on the job surface
     */
    public Optional<String> errorCode() {
        return Optional.ofNullable(errorCode);
    }

    /**
     * The failure kind, folded from the envelope code, the unified {@code error.code}, the stable
     * English message where the code is not specific enough, and the HTTP status, in that order.
     *
     * @return the failure kind
     */
    @Override
    public SparkRayErrorKind kind() {
        switch (businessCode) {
            case 40004: return SparkRayErrorKind.INVALID_REQUEST;
            case 40201: return SparkRayErrorKind.INSUFFICIENT_BALANCE;
            case 40202: return SparkRayErrorKind.SPEND_CAP_EXCEEDED;
            case 40301: return SparkRayErrorKind.MODEL_NOT_ALLOWED;
            case 40302: return SparkRayErrorKind.IP_NOT_ALLOWED;
            case 40303: return SparkRayErrorKind.MODEL_UNAVAILABLE;
            case 40310: return SparkRayErrorKind.EMAIL_NOT_VERIFIED;
            case 40901: return SparkRayErrorKind.PRICE_CHANGED;
            case 42901: return SparkRayErrorKind.CONCURRENCY_LIMIT;
            default: break;
        }
        if (errorCode != null) {
            switch (errorCode) {
                case "insufficient_balance": return SparkRayErrorKind.INSUFFICIENT_BALANCE;
                case "spend_cap_exceeded": return SparkRayErrorKind.SPEND_CAP_EXCEEDED;
                case "model_not_allowed": return SparkRayErrorKind.MODEL_NOT_ALLOWED;
                default: break;
            }
        }
        // The /v1 code is often less specific than the cause ("forbidden", "invalid_request", or
        // "task_creation_failed" from an older service); these stable English fragments refine it,
        // each for its own status only.
        String lowered = originalMessage() == null ? "" : originalMessage().toLowerCase(Locale.ROOT);
        if (httpStatus == 402 && lowered.contains("insufficient balance")) {
            return SparkRayErrorKind.INSUFFICIENT_BALANCE;
        }
        if (httpStatus == 402 && lowered.contains("spend cap exceeded")) {
            return SparkRayErrorKind.SPEND_CAP_EXCEEDED;
        }
        if (httpStatus == 403 && lowered.contains("model not allowed")) {
            return SparkRayErrorKind.MODEL_NOT_ALLOWED;
        }
        if (httpStatus == 403 && lowered.contains("ip not allowed")) {
            return SparkRayErrorKind.IP_NOT_ALLOWED;
        }
        if (httpStatus == 403 && lowered.contains("isn't available on this account")) {
            return SparkRayErrorKind.MODEL_UNAVAILABLE;
        }
        if (httpStatus == 409 && lowered.contains("review the updated price")) {
            return SparkRayErrorKind.PRICE_CHANGED;
        }
        if (httpStatus == 409 && lowered.contains("new idempotency key")) {
            return SparkRayErrorKind.IDEMPOTENCY_CONFLICT;
        }
        if (httpStatus == 429 && lowered.contains("too many active tasks")) {
            return SparkRayErrorKind.CONCURRENCY_LIMIT;
        }
        if (httpStatus == 503 && lowered.contains("pricing is temporarily unavailable")) {
            return SparkRayErrorKind.PRICING_UNAVAILABLE;
        }
        if (errorCode != null) {
            switch (errorCode) {
                case "invalid_api_key": return SparkRayErrorKind.AUTHENTICATION;
                case "rate_limit_exceeded": return SparkRayErrorKind.RATE_LIMIT;
                case "not_found":
                case "model_not_found": return SparkRayErrorKind.NOT_FOUND;
                default: break;
            }
        }
        if (httpStatus == 503 && pricing) {
            return SparkRayErrorKind.PRICING_UNAVAILABLE;
        }
        switch (httpStatus) {
            case 400:
            case 413: return SparkRayErrorKind.INVALID_REQUEST;
            case 401: return SparkRayErrorKind.AUTHENTICATION;
            case 402: return SparkRayErrorKind.BILLING;
            case 403: return SparkRayErrorKind.PERMISSION;
            case 404: return SparkRayErrorKind.NOT_FOUND;
            case 409: return SparkRayErrorKind.CONFLICT;
            case 410: return SparkRayErrorKind.GONE;
            case 429: return SparkRayErrorKind.RATE_LIMIT;
            default: return httpStatus >= 500 ? SparkRayErrorKind.SERVER : SparkRayErrorKind.OTHER;
        }
    }

    /**
     * Transport status, or 0 when no response was received.
     *
     * @return the HTTP status, or 0 when no response was received
     */
    public int httpStatus() {
        return httpStatus;
    }

    /**
     * Envelope {@code code}, or 0 when the body carried none.
     *
     * <p>This is the value to branch on. Messages are prose, they are translated, and they are
     * not part of the contract.
     *
     * @return the envelope code, or 0 when the body carried none
     */
    public int businessCode() {
        return businessCode;
    }

    /**
     * Envelope {@code request_id}, or an empty string. Quote it in support requests.
     *
     * @return the correlation identifier, or an empty string
     */
    public String requestId() {
        return requestId;
    }

    /**
     * {@code Retry-After} as sent by the service, when it sent one.
     *
     * @return the delay the service asked for, when it asked
     */
    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    /**
     * The failure envelope's {@code data.reason}, when the service sent one.
     *
     * <p>Branch on this, alongside {@link #businessCode()}, rather than on the message. The
     * documented values are {@code ASSET_UNAVAILABLE}, {@code CONFLICT}, {@code INVALID_FILTER},
     * {@code LIBRARY_FULL}, {@code QUOTE_REQUIRED}, {@code RETRY_IN_BATCH} and
     * {@code RETRY_UNAVAILABLE}; any other string the service sends is carried here unchanged, so
     * keep a default branch and handle an unknown value like an absent one. {@code code}, the HTTP
     * status and the message are the same with or without a reason.
     *
     * @return the raw reason, or empty when the failure carried none
     */
    public Optional<String> reason() {
        return Optional.ofNullable(reason);
    }

    /**
     * Whether resending the identical request could plausibly succeed.
     *
     * <p>This answers "is the failure transient", which is not the same question as "is it safe
     * to resend". For task creation the second question is decided by the
     * {@code Idempotency-Key}, which is why {@link SparkRayClient#createTask(CreateTaskRequest, String)} only enables
     * automatic retries when a key was supplied.
     *
     * @return true when an identical request could plausibly succeed later
     */
    public boolean transientFailure() {
        if (NON_RETRYABLE_BUSINESS_CODES.contains(businessCode) || kind() == SparkRayErrorKind.CONCURRENCY_LIMIT) {
            return false;
        }
        return RETRYABLE_HTTP_STATUS.contains(httpStatus) || RETRYABLE_BUSINESS_CODES.contains(businessCode);
    }

    /**
     * What to do about this failure.
     *
     * <p>Usually one sentence about its code. When the task exists, how to read it comes first. When
     * it only may exist ({@link #outcomeUnknown()}), how to get it back is the whole answer: advice
     * for the code, such as "nothing was created" or "submit again", does not hold then.
     *
     * <p>Intended for logs and operator-facing messages. Programs should branch on
     * {@link #businessCode()}.
     *
     * @return the fix, in prose
     */
    public String remediation() {
        String recovery = recovery();
        if (recovery == null) {
            return remediationByCause();
        }
        String first = Character.toUpperCase(recovery.charAt(0)) + recovery.substring(1) + ".";
        return taskId().isEmpty() ? first : first + " " + remediationByCause();
    }

    private String remediationByCause() {
        // A reason is more specific than the code it rides on, and the generic advice for its HTTP
        // status would point at the wrong fix.
        if (reason != null) {
            String byReason = switch (reason) {
                case "LIBRARY_FULL" -> "The asset library is full. Delete assets you no longer need, then save again.";
                case "ASSET_UNAVAILABLE" -> "The source file is no longer available, so it cannot be used or saved.";
                case "QUOTE_REQUIRED" -> "expectedCost must be a positive decimal USD amount; send the amount "
                        + "from a fresh quote, or omit it.";
                case "RETRY_UNAVAILABLE" -> "This task cannot be retried: it is being verified, its content was "
                        + "purged, or it was never accepted. Submit a new task instead.";
                case "RETRY_IN_BATCH" -> "The service does not retry this task on its own. Submit a new task "
                        + "instead.";
                case "INVALID_FILTER" -> "A list filter or cursor was rejected. Fix it and send the request again.";
                default -> null;
            };
            if (byReason != null) {
                return byReason;
            }
        }
        switch (kind()) {
            case PRICE_CHANGED:
                return "The price went up after the quote, so nothing was created. Quote again, review the new "
                        + "price, and submit with the new expectedCost; never resubmit automatically.";
            case IDEMPOTENCY_CONFLICT:
                return "This Idempotency-Key was already used for a different request. A changed request needs a "
                        + "new key.";
            case CONCURRENCY_LIMIT:
                return "Too many active tasks. Wait for a running task to finish, then submit again.";
            case PRICING_UNAVAILABLE:
                return "Pricing is temporarily unavailable, so no price can be checked. Retry later; nothing was "
                        + "created.";
            case INSUFFICIENT_BALANCE:
                return "Insufficient balance. Add funds, then submit again.";
            case SPEND_CAP_EXCEEDED:
                return "A spend cap was reached. Raise the cap or wait for the next window.";
            case MODEL_NOT_ALLOWED:
                return "This model is not allowed for this API key. Use another key or change the key's model list.";
            case IP_NOT_ALLOWED:
                return "This client IP is not allowed for this API key.";
            case MODEL_UNAVAILABLE:
                return "This model is not available on this account. Use another model; changing the key's "
                        + "permissions does not help.";
            case EMAIL_NOT_VERIFIED:
                return "The account has not verified its email address, which blocks uploads, file imports and "
                        + "creating API keys; running models is not affected. Open the verification link sent at "
                        + "sign-up, or send a new one from the Console. The same key works once the address is "
                        + "verified.";
            default:
                break;
        }
        return switch (businessCode) {
            case 40003 -> "The stored bytes, media type or file signature do not match the upload ticket. "
                    + "Request a fresh ticket and upload the file again; repeating the commit cannot fix it.";
            case 40004 -> "The request is valid but no deployment serves this exact parameter combination. "
                    + "Change the parameter named in the message and submit again; an unchanged retry fails "
                    + "identically.";
            case 40201 -> "Insufficient balance. Add funds, then submit again.";
            case 40202 -> "A spend cap was reached. Raise the cap or wait for the next window.";
            case 50301 -> "This model has no usable deployment or effective price at the moment. Back off and "
                    + "retry, or select another model.";
            case 50302 -> "A synchronous generation failed upstream and the charge was already refunded. Retry "
                    + "under a NEW Idempotency-Key: the original key replays the recorded failure.";
            case 503 -> "A dependency is temporarily unavailable. Honour Retry-After, then retry.";
            default -> switch (httpStatus) {
                case 401 -> "The API key is missing, malformed, expired or revoked.";
                case 403 -> "This key lacks the permission this route needs. Use a key with that permission; "
                        + "adding funds does not help.";
                case 404 -> "No such resource for this account and API key; the two cases are deliberately "
                        + "indistinguishable.";
                case 409 -> "The request conflicts with the current state of the resource; read it again before "
                        + "deciding what to send.";
                case 413 -> "The request body exceeds the accepted size. Upload large media through the upload "
                        + "endpoints instead of inlining it.";
                case 429 -> "Rate limited. Wait for Retry-After, then retry.";
                default -> "Quote request_id to support if this persists.";
            };
        };
    }

    /**
     * Status, code, request ID, reason, message and remediation on a single line, for logs.
     *
     * @return a single-line summary suitable for a log record
     */
    public String describe() {
        StringBuilder out = new StringBuilder("HTTP ").append(httpStatus);
        if (businessCode != 0) {
            out.append(" code ").append(businessCode);
        }
        if (!requestId.isEmpty()) {
            out.append(" request_id=").append(requestId);
        }
        if (reason != null) {
            out.append(" reason=").append(reason);
        }
        if (errorCode != null) {
            out.append(" error.code=").append(errorCode);
        }
        // The message without its recovery advice: remediation() opens with it.
        return out.append(": ").append(originalMessage()).append(" -> ").append(remediation()).toString();
    }
}
