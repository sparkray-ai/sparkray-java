package ai.sparkray;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Authenticates SparkRay webhook deliveries: a task's {@code webhookUrl} and registered account
 * webhook endpoints.
 *
 * <p>The scheme: {@code X-SparkRay-Signature: v1=<hex>} where
 * {@code hex = HMAC-SHA256(secret, "<timestamp>" + "." + <raw request body bytes>)} and
 * {@code <timestamp>} is the {@code X-SparkRay-Timestamp} header (Unix seconds). During a secret
 * rotation the service also sends {@code X-SparkRay-Previous-Signature}; a delivery is accepted
 * when <em>either</em> header matches. The comparison is constant-time, and a timestamp outside
 * the tolerance (300 seconds by default) is rejected.
 *
 * <p>The secret is the account webhook signing key for a per-task {@code webhookUrl}, or the
 * endpoint's own secret for a registered endpoint. Build one verifier per secret and reuse it;
 * instances are immutable and thread-safe, and the secret never appears in an exception message.
 *
 * <p>Treat a delivery as a hint: answer 2xx quickly, deduplicate on
 * {@link WebhookDelivery#deliveryId()}, and read {@link SparkRayClient#getTask(String)} for the
 * authoritative record.
 *
 * <pre>{@code
 * CallbackSignatureVerifier verifier =
 *         new CallbackSignatureVerifier(System.getenv("SPARKRAY_WEBHOOK_SECRET"));
 *
 * byte[] body = request.getInputStream().readAllBytes();   // the raw bytes, never re-serialized
 * WebhookDelivery delivery = verifier.verify(body, request::getHeader);
 * }</pre>
 */
public final class CallbackSignatureVerifier {

    /** Header carrying {@code v1=<hex>}. */
    public static final String SIGNATURE_HEADER = "X-SparkRay-Signature";

    /** Header carrying the signature under the previous secret, during a rotation. */
    public static final String PREVIOUS_SIGNATURE_HEADER = "X-SparkRay-Previous-Signature";

    /** Header carrying the Unix timestamp (seconds) the signature covers. */
    public static final String TIMESTAMP_HEADER = "X-SparkRay-Timestamp";

    /** Header carrying the delivery ID; deduplicate on it. */
    public static final String DELIVERY_HEADER = "X-SparkRay-Delivery";

    /** Header carrying the event name. */
    public static final String EVENT_HEADER = "X-SparkRay-Event";

    /** Default accepted clock skew in either direction. */
    public static final Duration DEFAULT_TOLERANCE = Duration.ofSeconds(300);

    private static final String SCHEME_PREFIX = "v1=";

    private final byte[] secret;
    private final Duration tolerance;
    private final Clock clock;
    private final ObjectMapper mapper;

    /**
     * A verifier with the default 300-second tolerance and the system clock.
     *
     * @param secret the webhook signing secret
     * @throws IllegalArgumentException when the secret is blank
     */
    public CallbackSignatureVerifier(String secret) {
        this(secret, DEFAULT_TOLERANCE, Clock.systemUTC(), SparkRayJson.DEFAULT);
    }

    /**
     * A verifier with a custom tolerance.
     *
     * @param secret    the webhook signing secret
     * @param tolerance accepted clock skew in either direction
     * @throws IllegalArgumentException when the secret is blank or the tolerance is negative
     */
    public CallbackSignatureVerifier(String secret, Duration tolerance) {
        this(secret, tolerance, Clock.systemUTC(), SparkRayJson.DEFAULT);
    }

    /**
     * A fully configured verifier.
     *
     * @param secret    the webhook signing secret
     * @param tolerance accepted clock skew in either direction
     * @param clock     the clock to compare timestamps against; injectable for tests
     * @param mapper    the mapper used to read the body; must have
     *                  {@link SparkRayClient#jacksonModule()} registered
     * @throws IllegalArgumentException when the secret is blank or the tolerance is negative
     */
    public CallbackSignatureVerifier(String secret, Duration tolerance, Clock clock, ObjectMapper mapper) {
        this.secret = Internal.requireText(secret, "secret").getBytes(StandardCharsets.UTF_8);
        Objects.requireNonNull(tolerance, "tolerance");
        if (tolerance.isNegative()) {
            throw new IllegalArgumentException("tolerance must not be negative");
        }
        this.tolerance = tolerance;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    /**
     * Verifies a delivery, taking the headers from a lookup function.
     *
     * <p>Convenient for servlet-style receivers: pass {@code request::getHeader}. HTTP header
     * names are case-insensitive, so the lookup must be too; most frameworks already are.
     *
     * @param rawBody      the exact bytes received, never a re-serialized copy
     * @param headerLookup returns a header value by name, or {@code null} when absent
     * @return the verified delivery
     * @throws NullPointerException     when either argument is null
     * @throws SparkRayWebhookException when the delivery is not authentic, is stale, or is
     *                                  malformed; respond 400 and discard it
     */
    public WebhookDelivery verify(byte[] rawBody, Function<String, String> headerLookup) {
        Objects.requireNonNull(headerLookup, "headerLookup");
        return verify(rawBody,
                headerLookup.apply(TIMESTAMP_HEADER),
                headerLookup.apply(SIGNATURE_HEADER),
                headerLookup.apply(PREVIOUS_SIGNATURE_HEADER),
                headerLookup.apply(DELIVERY_HEADER));
    }

    /**
     * Verifies a delivery from explicit header values.
     *
     * <p>Authenticity is checked before freshness: a stale but genuine delivery and a forged one
     * are different incidents, and reporting a forgery as "stale" would hide it.
     *
     * @param rawBody           the exact bytes received
     * @param timestamp         value of {@value #TIMESTAMP_HEADER}
     * @param signature         value of {@value #SIGNATURE_HEADER}
     * @param previousSignature value of {@value #PREVIOUS_SIGNATURE_HEADER}, or {@code null}
     * @param deliveryId        value of {@value #DELIVERY_HEADER}, or {@code null}
     * @return the verified delivery
     * @throws NullPointerException     when {@code rawBody} is null
     * @throws SparkRayWebhookException when a header is missing or malformed, neither signature
     *                                  matches, the timestamp is outside the tolerance, or the body
     *                                  is not a JSON object
     */
    public WebhookDelivery verify(byte[] rawBody, String timestamp, String signature, String previousSignature,
                                  String deliveryId) {
        Objects.requireNonNull(rawBody, "rawBody");
        String sentAtText = requireHeader(timestamp, TIMESTAMP_HEADER);
        long sentAt = parseTimestamp(sentAtText);
        requireHeader(signature, SIGNATURE_HEADER);

        // Sign the timestamp text as received, not the number it parses into, so that the
        // signature covers the header verbatim.
        byte[] expected = hex(sentAtText, rawBody, secret).getBytes(StandardCharsets.US_ASCII);
        boolean matched = false;
        List<String> candidates = candidates(signature);
        candidates.addAll(candidates(previousSignature));
        for (String candidate : candidates) {
            // Constant-time: String.equals returns at the first differing byte. Every candidate is
            // compared, so the time taken does not reveal which one matched.
            matched |= MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII));
        }
        if (!matched) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.SIGNATURE_MISMATCH,
                    "the delivery signature does not match; the request did not come from SparkRay");
        }

        long skewSeconds = Math.abs(clock.instant().getEpochSecond() - sentAt);
        if (skewSeconds > tolerance.toSeconds()) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.TIMESTAMP_OUTSIDE_TOLERANCE,
                    "the delivery is signed correctly but its timestamp is " + skewSeconds
                            + "s away from now, outside the " + tolerance.toSeconds() + "s window");
        }

        JsonNode body = readBody(rawBody);
        String event = textOrNull(body.get("event"));
        String taskId = textOrNull(body.get("taskId"));
        TaskRecord task = taskId == null ? null : readTask(body);
        String delivery = deliveryId == null || deliveryId.isBlank() ? null : deliveryId.trim();
        return new WebhookDelivery(event, delivery, taskId, task, body);
    }

    /**
     * Computes the {@value #SIGNATURE_HEADER} value for a delivery.
     *
     * <p>Exposed so that tests and local receivers can produce a delivery this verifier accepts,
     * without reimplementing the scheme and drifting from it.
     *
     * @param timestamp Unix timestamp in seconds
     * @param rawBody   the exact bytes of the body
     * @param secret    the webhook signing secret
     * @return {@code v1=} followed by the lowercase hex HMAC-SHA256
     * @throws NullPointerException     when {@code rawBody} is null
     * @throws IllegalArgumentException when {@code secret} is blank
     */
    public static String sign(long timestamp, byte[] rawBody, String secret) {
        Objects.requireNonNull(rawBody, "rawBody");
        return SCHEME_PREFIX + hex(Long.toString(timestamp), rawBody,
                Internal.requireText(secret, "secret").getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(String timestamp, byte[] rawBody, byte[] secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            return HexFormat.of().formatHex(mac.doFinal());
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException(
                    "HmacSHA256 is required of every Java platform but is unavailable here", unavailable);
        }
    }

    // A header may carry several comma-separated values; only v1= entries are signatures of this
    // scheme. Hex is compared lowercase.
    private static List<String> candidates(String header) {
        List<String> found = new ArrayList<>();
        if (header == null) {
            return found;
        }
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith(SCHEME_PREFIX)) {
                found.add(trimmed.substring(SCHEME_PREFIX.length()).trim().toLowerCase(Locale.ROOT));
            }
        }
        return found;
    }

    private static String requireHeader(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.MISSING_HEADER,
                    name + " is missing");
        }
        return value.trim();
    }

    private static long parseTimestamp(String value) {
        if (!value.matches("[0-9]{1,18}")) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.MALFORMED_TIMESTAMP,
                    TIMESTAMP_HEADER + " is not a Unix timestamp in seconds");
        }
        return Long.parseLong(value);
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    }

    private JsonNode readBody(byte[] rawBody) {
        try {
            JsonNode body = mapper.readTree(rawBody);
            if (body == null || !body.isObject()) {
                throw new SparkRayWebhookException(SparkRayWebhookException.Reason.MALFORMED_BODY,
                        "the delivery body was not a JSON object");
            }
            return body;
        } catch (IOException malformed) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.MALFORMED_BODY,
                    "the delivery body was not valid JSON");
        }
    }

    // A task event carries taskId, model, state, settled, cost, createdAt and, when present,
    // completedAt, output, errorCode and errorMessage: the same names as a task record.
    private TaskRecord readTask(JsonNode body) {
        try {
            return mapper.treeToValue(body, TaskRecord.class);
        } catch (JsonProcessingException malformed) {
            throw new SparkRayWebhookException(SparkRayWebhookException.Reason.MALFORMED_BODY,
                    "the delivery body did not contain a readable task event");
        }
    }
}
