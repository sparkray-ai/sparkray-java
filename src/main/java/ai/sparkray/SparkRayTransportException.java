package ai.sparkray;

/** No usable answer was obtained: DNS, TLS, a dropped connection, an interrupted thread. */
public sealed class SparkRayTransportException extends SparkRayException
        permits SparkRayTimeoutException {

    private static final long serialVersionUID = 1L;

    /** @param message what failed */
    public SparkRayTransportException(String message) {
        super(message);
    }

    /**
     * @param message what failed
     * @param cause   the underlying I/O or interruption failure
     */
    public SparkRayTransportException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * {@link SparkRayErrorKind#TRANSPORT}.
     *
     * @return {@link SparkRayErrorKind#TRANSPORT}
     */
    @Override
    public SparkRayErrorKind kind() {
        return SparkRayErrorKind.TRANSPORT;
    }
}
