package ai.sparkray;

/**
 * Base of the client's error taxonomy.
 *
 * <p>Sealed, so {@code switch} over it is exhaustive and a new failure category added in a
 * future release is a compile error at the call site rather than a silent fall-through.
 *
 * <p>The {@code permits} clause is written out because the subclasses live in files of their own.
 * A sealed hierarchy declared across several files has to name its members explicitly; the
 * implicit form is only available when they are nested in the same source file.
 */
public abstract sealed class SparkRayException extends RuntimeException
        permits SparkRayApiException, SparkRayProtocolException, SparkRayTransportException,
                SparkRayWaitTimeoutException, SparkRayUploadException, SparkRayWebhookException,
                SparkRaySpendGuardException, SparkRayTaskFailedException, SparkRayStreamException {

    private static final long serialVersionUID = 1L;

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
}
