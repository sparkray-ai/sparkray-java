package ai.sparkray;

import java.time.Duration;
import java.util.Optional;

/**
 * A response arrived but did not match the contract: not JSON, not the
 * {@code {code,msg,data,request_id}} envelope, or a {@code data} payload that could not be
 * mapped.
 *
 * <p>Distinct from {@link SparkRayApiException} on purpose. That one means the service said no;
 * this one means something in between spoke for it, which in practice is a proxy, a captive
 * portal or a misconfigured base URL.
 */
public final class SparkRayProtocolException extends SparkRayException {

    private static final long serialVersionUID = 1L;

    /**
     * @serial the status of the response that could not be understood, or 0
     */
    private final int httpStatus;

    private final transient Duration retryAfter;

    /**
     * @param message    what was expected and what arrived
     * @param httpStatus status of the offending response, or 0 when unknown
     * @param cause      the parse failure, when there was one
     */
    public SparkRayProtocolException(String message, int httpStatus, Throwable cause) {
        this(message, httpStatus, cause, null);
    }

    SparkRayProtocolException(String message, int httpStatus, Throwable cause, Duration retryAfter) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.retryAfter = retryAfter;
    }

    /**
     * Status of the response that could not be understood, or 0.
     *
     * @return the HTTP status of the response that could not be understood, or 0
     */
    public int httpStatus() {
        return httpStatus;
    }

    Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    /**
     * Always {@link SparkRayErrorKind#PROTOCOL}.
     *
     * @return Always {@link SparkRayErrorKind#PROTOCOL}
     */
    @Override
    public SparkRayErrorKind kind() {
        return SparkRayErrorKind.PROTOCOL;
    }
}
