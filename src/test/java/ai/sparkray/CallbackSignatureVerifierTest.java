package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Webhook verification per the contract: {@code X-SparkRay-Signature: v1=<hex>} over
 * {@code "<timestamp>.<raw body>"}, the previous-signature header during a rotation, a constant-time
 * compare and a 300-second tolerance.
 */
class CallbackSignatureVerifierTest {

    private static final String SECRET = "whsec_test_0000";
    private static final long NOW = 1_765_533_600L;
    private static final byte[] BODY = ("{\"event\":\"task.succeeded\",\"taskId\":\"sr_1\",\"model\":\"publisher/model-2.0/"
            + "text-to-image\",\"state\":\"succeeded\",\"settled\":true,\"cost\":\"0.050000000\","
            + "\"createdAt\":\"2026-12-12T10:00:00Z\",\"completedAt\":\"2026-12-12T10:01:00Z\"}")
            .getBytes(StandardCharsets.UTF_8);

    private static CallbackSignatureVerifier verifier(String secret) {
        return new CallbackSignatureVerifier(secret, CallbackSignatureVerifier.DEFAULT_TOLERANCE,
                Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), SparkRayClient.newObjectMapper());
    }

    // An independent computation of the scheme, so the test does not only check sign() against itself.
    private static String reference(long timestamp, byte[] body, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] head = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signed = new byte[head.length + body.length];
        System.arraycopy(head, 0, signed, 0, head.length);
        System.arraycopy(body, 0, signed, head.length, body.length);
        return "v1=" + HexFormat.of().formatHex(mac.doFinal(signed));
    }

    private static SparkRayWebhookException.Reason rejected(Runnable call) {
        SparkRayWebhookException failure = assertThrows(SparkRayWebhookException.class, call::run);
        assertEquals(SparkRayErrorKind.WEBHOOK_VERIFICATION, failure.kind());
        assertFalse(failure.getMessage().contains(SECRET), "the secret never appears in a message");
        return failure.reason();
    }

    @Test
    @DisplayName("sign() is v1= lowercase hex HMAC-SHA256 over \"<timestamp>.<raw body>\"")
    void signMatchesTheScheme() throws Exception {
        String signature = CallbackSignatureVerifier.sign(NOW, BODY, SECRET);

        assertEquals(reference(NOW, BODY, SECRET), signature);
        assertTrue(signature.matches("v1=[0-9a-f]{64}"));
    }

    @Test
    @DisplayName("a genuine delivery verifies and maps event, task fields and the delivery ID")
    void genuine() {
        String signature = CallbackSignatureVerifier.sign(NOW, BODY, SECRET);
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("x-sparkray-timestamp", Long.toString(NOW));
        headers.put("x-sparkray-signature", signature);
        headers.put("x-sparkray-delivery", "dlv_1");
        headers.put("x-sparkray-event", "task.succeeded");

        WebhookDelivery delivery = verifier(SECRET).verify(BODY, headers::get);

        assertEquals("task.succeeded", delivery.event());
        assertEquals("sr_1", delivery.taskId());
        assertEquals("dlv_1", delivery.delivery().orElseThrow());
        assertFalse(delivery.test());
        TaskRecord task = delivery.task().orElseThrow();
        assertEquals(TaskState.SUCCEEDED, task.state());
        assertTrue(task.settled());
        assertEquals(new BigDecimal("0.050000000"), task.cost());
    }

    @Test
    @DisplayName("during a rotation the previous signature alone is enough, and uppercase hex is accepted")
    void rotation() {
        String old = CallbackSignatureVerifier.sign(NOW, BODY, "whsec_old_0000");
        String current = CallbackSignatureVerifier.sign(NOW, BODY, SECRET);

        verifier("whsec_old_0000").verify(BODY, Long.toString(NOW), current, old, null);
        verifier(SECRET).verify(BODY, Long.toString(NOW), "v1=" + current.substring(3).toUpperCase(Locale.ROOT),
                null, null);
        verifier(SECRET).verify(BODY, Long.toString(NOW), "v0=abc, " + current, null, null);
    }

    @Test
    @DisplayName("a tampered body, a wrong secret or a foreign scheme is a signature mismatch")
    void mismatch() {
        String signature = CallbackSignatureVerifier.sign(NOW, BODY, SECRET);
        byte[] tampered = new String(BODY, StandardCharsets.UTF_8).replace("0.050000000", "0.000000001")
                .getBytes(StandardCharsets.UTF_8);
        String ts = Long.toString(NOW);

        assertEquals(SparkRayWebhookException.Reason.SIGNATURE_MISMATCH,
                rejected(() -> verifier(SECRET).verify(tampered, ts, signature, null, null)));
        assertEquals(SparkRayWebhookException.Reason.SIGNATURE_MISMATCH,
                rejected(() -> verifier("whsec_other_0000").verify(BODY, ts, signature, null, null)));
        assertEquals(SparkRayWebhookException.Reason.SIGNATURE_MISMATCH,
                rejected(() -> verifier(SECRET).verify(BODY, ts, signature.substring(3), null, null)));
        assertEquals(SparkRayWebhookException.Reason.SIGNATURE_MISMATCH,
                rejected(() -> verifier(SECRET).verify(BODY, Long.toString(NOW + 1), signature, null, null)),
                "the timestamp is part of what is signed");
    }

    @Test
    @DisplayName("a timestamp beyond 300 seconds is rejected; exactly 300 is accepted")
    void tolerance() {
        long stale = NOW - 301;
        long edge = NOW - 300;

        assertEquals(SparkRayWebhookException.Reason.TIMESTAMP_OUTSIDE_TOLERANCE,
                rejected(() -> verifier(SECRET).verify(BODY, Long.toString(stale),
                        CallbackSignatureVerifier.sign(stale, BODY, SECRET), null, null)));
        verifier(SECRET).verify(BODY, Long.toString(edge), CallbackSignatureVerifier.sign(edge, BODY, SECRET), null, null);
        assertEquals(Duration.ofSeconds(300), CallbackSignatureVerifier.DEFAULT_TOLERANCE);
    }

    @Test
    @DisplayName("missing headers and a malformed timestamp are refused before any comparison")
    void malformedHeaders() {
        String signature = CallbackSignatureVerifier.sign(NOW, BODY, SECRET);

        assertEquals(SparkRayWebhookException.Reason.MISSING_HEADER,
                rejected(() -> verifier(SECRET).verify(BODY, null, signature, null, null)));
        assertEquals(SparkRayWebhookException.Reason.MISSING_HEADER,
                rejected(() -> verifier(SECRET).verify(BODY, Long.toString(NOW), " ", null, null)));
        assertEquals(SparkRayWebhookException.Reason.MALFORMED_TIMESTAMP,
                rejected(() -> verifier(SECRET).verify(BODY, "12a", signature, null, null)));
        assertEquals(SparkRayWebhookException.Reason.MALFORMED_TIMESTAMP,
                rejected(() -> verifier(SECRET).verify(BODY, "-5", signature, null, null)));
    }

    @Test
    @DisplayName("webhook.test verifies, is flagged as a test and carries no task")
    void testEvent() {
        byte[] body = "{\"event\":\"webhook.test\",\"test\":true,\"version\":1}".getBytes(StandardCharsets.UTF_8);
        WebhookDelivery delivery = verifier(SECRET).verify(body, Long.toString(NOW),
                CallbackSignatureVerifier.sign(NOW, body, SECRET), null, "dlv_test");

        assertTrue(delivery.test());
        assertTrue(delivery.task().isEmpty());
        assertEquals("dlv_test", delivery.deliveryId());
    }

    @Test
    @DisplayName("a correctly signed body that is not a JSON object is malformed")
    void notAnObject() {
        byte[] body = "[1,2]".getBytes(StandardCharsets.UTF_8);
        assertEquals(SparkRayWebhookException.Reason.MALFORMED_BODY,
                rejected(() -> verifier(SECRET).verify(body, Long.toString(NOW),
                        CallbackSignatureVerifier.sign(NOW, body, SECRET), null, null)));
    }

    @Test
    @DisplayName("a blank secret or a negative tolerance is a construction error")
    void construction() {
        assertThrows(IllegalArgumentException.class, () -> new CallbackSignatureVerifier(" "));
        assertThrows(IllegalArgumentException.class,
                () -> new CallbackSignatureVerifier(SECRET, Duration.ofSeconds(-1)));
    }
}
