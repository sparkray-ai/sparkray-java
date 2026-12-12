package ai.sparkray;

import java.time.Duration;

/**
 * A local deadline elapsed.
 *
 * <p>Nothing was cancelled remotely. For a request that may already have been accepted, treat
 * this as "outcome unknown" rather than "did not happen".
 */
public final class SparkRayTimeoutException extends SparkRayTransportException {

    private static final long serialVersionUID = 1L;

    private final transient Duration timeout;

    /** @param timeout the local budget that elapsed */
    public SparkRayTimeoutException(Duration timeout) {
        super("request exceeded the local " + timeout.toMillis() + "ms timeout");
        this.timeout = timeout;
    }

    /**
     * The budget that elapsed.
     *
     * @return the local budget that elapsed
     */
    public Duration timeout() {
        return timeout;
    }

    /**
     * Always {@link SparkRayErrorKind#TIMEOUT}.
     *
     * @return Always {@link SparkRayErrorKind#TIMEOUT}
     */
    @Override
    public SparkRayErrorKind kind() {
        return SparkRayErrorKind.TIMEOUT;
    }
}
