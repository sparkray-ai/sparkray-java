package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The text stream: the status and content type are checked before parsing, a JSON error body is a
 * typed error, an error inside the stream and a stream without [DONE] keep the partial text and
 * the task ID, and nothing is ever retried, because a retry is a second paid request.
 */
class TextStreamTest {

    private static final String MODEL = "publisher/text-model";
    private static final Map<String, Object> INPUT =
            Map.of("messages", List.of(Map.of("role", "user", "content", "Say hello")));

    private static String chunk(String content) {
        return "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + content + "\"}}]}\n\n";
    }

    /** Answers every stream request with one fixed response. */
    private static StubServer answering(int status, String contentType, String body) throws IOException {
        StubServer server = new StubServer();
        return server.on("/api/v1/jobs/stream", (request, exchange) -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.getResponseHeaders().add("X-SparkRay-Task-Id", "sr_stream");
            exchange.getResponseHeaders().add("X-SparkRay-Request-Id", "req_stream");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    @Test
    @DisplayName("a complete stream hands each piece to the callback and returns the whole text and the task ID")
    void completeStream() throws Exception {
        String body = ": keep-alive\n\n" + chunk("Hel") + "event: message\n" + chunk("lo")
                + "data: {\"choices\":[{\"index\":0,\"delta\":{}}]}\n\n" + "data: [DONE]\n\n";
        try (StubServer server = answering(200, "text/event-stream; charset=utf-8", body)) {
            List<String> pieces = new ArrayList<>();
            StreamedText answer = server.client().streamText(MODEL, INPUT, pieces::add);

            assertEquals("Hello", answer.text());
            assertEquals("sr_stream", answer.taskId());
            assertEquals(List.of("Hel", "lo"), pieces, "an event without content adds nothing");

            StubServer.Recorded sent = server.first("/jobs/stream");
            assertEquals("POST", sent.method());
            assertEquals("text/event-stream", sent.header("Accept"));
            JsonNode json = SparkRayClient.newObjectMapper().readTree(sent.body());
            assertEquals(MODEL, json.get("model").asText());
            assertEquals("Say hello", json.get("input").get("messages").get(0).get("content").asText());
        }
    }

    @Test
    @DisplayName("a stream that ends without [DONE] is interrupted, keeps the partial text and is not retried")
    void endWithoutDone() throws Exception {
        try (StubServer server = answering(200, "text/event-stream", chunk("Hel"))) {
            SparkRayStreamException cut = assertThrows(SparkRayStreamException.class,
                    () -> server.clientBuilder().maxRetries(3).build().streamText(MODEL, INPUT, null));

            assertEquals(SparkRayErrorKind.STREAM_INTERRUPTED, cut.kind());
            assertEquals("Hel", cut.partialText());
            assertEquals("sr_stream", cut.taskId());
            assertEquals(1, server.count("/jobs/stream"), "a retry would be a second paid request");
        }
    }

    @Test
    @DisplayName("an error object inside a data event raises a stream error with the partial text")
    void errorInsideTheStream() throws Exception {
        String body = chunk("Hel") + "data: {\"error\":{\"message\":\"upstream reset\",\"type\":\"api_error\"}}\n\n";
        try (StubServer server = answering(200, "text/event-stream", body)) {
            SparkRayStreamException failed = assertThrows(SparkRayStreamException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));

            assertEquals(SparkRayErrorKind.STREAM_ERROR, failed.kind());
            assertTrue(failed.getMessage().contains("upstream reset"), failed.getMessage());
            assertEquals("Hel", failed.partialText());
            assertEquals("sr_stream", failed.taskId());
        }
    }

    @Test
    @DisplayName("an event that is not JSON is a stream error, not a parse crash")
    void malformedEvent() throws Exception {
        try (StubServer server = answering(200, "text/event-stream", chunk("Hi") + "data: {not json\n\n")) {
            SparkRayStreamException failed = assertThrows(SparkRayStreamException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));

            assertEquals(SparkRayErrorKind.STREAM_ERROR, failed.kind());
            assertEquals("Hi", failed.partialText());
        }
    }

    @Test
    @DisplayName("a JSON error before the stream starts is a typed API error, and a 503 is not retried")
    void refusalBeforeTheStream() throws Exception {
        try (StubServer server = answering(402, "application/json",
                "{\"code\":40201,\"msg\":\"insufficient balance\",\"request_id\":\"req_402\"}")) {
            SparkRayApiException refused = assertThrows(SparkRayApiException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));

            assertEquals(402, refused.httpStatus());
            assertEquals(40201, refused.businessCode());
            assertEquals(SparkRayErrorKind.INSUFFICIENT_BALANCE, refused.kind());
            assertEquals("req_402", refused.requestId());
        }

        try (StubServer server = answering(503, "application/json",
                "{\"code\":503,\"msg\":\"temporarily unavailable\"}")) {
            SparkRayApiException unavailable = assertThrows(SparkRayApiException.class,
                    () -> server.clientBuilder().maxRetries(3).build().streamText(MODEL, INPUT, null));

            assertEquals(503, unavailable.httpStatus());
            assertEquals("req_stream", unavailable.requestId(), "the header request ID is used when the body has none");
            assertTrue(unavailable.transientFailure(), "transient, yet a stream is still never resent");
            assertEquals(1, server.count("/jobs/stream"));
        }
    }

    @Test
    @DisplayName("a success envelope or a non-JSON body instead of an event stream is a protocol error")
    void notAnEventStream() throws Exception {
        try (StubServer server = answering(200, "application/json", StubServer.envelope("{\"text\":\"Hello\"}"))) {
            SparkRayProtocolException wrong = assertThrows(SparkRayProtocolException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));
            assertEquals(200, wrong.httpStatus());
        }

        try (StubServer server = answering(502, "text/html", "<html>bad gateway</html>")) {
            SparkRayProtocolException html = assertThrows(SparkRayProtocolException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));
            assertEquals(502, html.httpStatus());
            assertEquals(1, server.count("/jobs/stream"));
        }
    }

    @Test
    @DisplayName("a blank model or a null input never leaves the process")
    void localValidation() throws Exception {
        try (StubServer server = answering(200, "text/event-stream", "data: [DONE]\n\n")) {
            SparkRayClient client = server.client();

            assertThrows(IllegalArgumentException.class, () -> client.streamText(" ", INPUT, null));
            assertThrows(NullPointerException.class, () -> client.streamText(MODEL, null, null));
            assertEquals(0, server.recorded().size());

            assertEquals("", client.streamText(MODEL, INPUT, null).text(),
                    "a stream with only [DONE] is complete and empty");
        }
    }

    @Test
    @DisplayName("an oversized SSE line without a newline is rejected cleanly while keeping partial text")
    void boundedSseLineLength() throws Exception {
        String oversized = chunk("ok") + "data: " + "a".repeat(2048) + "\n\n";
        try (StubServer server = answering(200, "text/event-stream", oversized)) {
            SparkRayClient client = server.clientBuilder().streamMaxLineBytes(512).build();
            SparkRayStreamException failed = assertThrows(SparkRayStreamException.class,
                    () -> client.streamText(MODEL, INPUT, null));

            assertEquals(SparkRayErrorKind.STREAM_ERROR, failed.kind());
            assertEquals("ok", failed.partialText());
            assertEquals("sr_stream", failed.taskId());
            assertTrue(failed.getMessage().contains("512"), failed.getMessage());
        }
    }

    @Test
    @DisplayName("a stalled SSE stream aborts after the idle read timeout and preserves partial text")
    void streamIdleReadTimeout() throws Exception {
        CountDownLatch releaseServer = new CountDownLatch(1);
        try (StubServer server = new StubServer().on("/api/v1/jobs/stream", (request, exchange) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().add("X-SparkRay-Task-Id", "sr_idle");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(chunk("partial").getBytes(StandardCharsets.UTF_8));
                out.flush();
                releaseServer.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        })) {
            SparkRayClient client = server.clientBuilder()
                    .streamIdleTimeout(Duration.ofMillis(80))
                    .build();

            SparkRayStreamException timedOut = assertThrows(SparkRayStreamException.class,
                    () -> client.streamText(MODEL, INPUT, null));

            assertEquals(SparkRayErrorKind.STREAM_INTERRUPTED, timedOut.kind());
            assertEquals("partial", timedOut.partialText());
            assertEquals("sr_idle", timedOut.taskId());
            assertInstanceOf(SparkRayTimeoutException.class, timedOut.getCause());
        } finally {
            releaseServer.countDown();
        }
    }

    @Test
    @DisplayName("a stream pausing longer than requestTimeout succeeds when within streamIdleTimeout")
    void reasoningPauseLongerThanRequestTimeoutSucceeds() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/jobs/stream", (request, exchange) -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().add("X-SparkRay-Task-Id", "sr_reason");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(chunk("think").getBytes(StandardCharsets.UTF_8));
                out.flush();
                Thread.sleep(90);
                out.write((chunk("ing") + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        })) {
            // Short requestTimeout (30ms), default streamIdleTimeout (5m): reasoning pause must not abort!
            SparkRayClient client = server.clientBuilder()
                    .requestTimeout(Duration.ofMillis(30))
                    .build();

            StreamedText answer = client.streamText(MODEL, INPUT, null);
            assertEquals("thinking", answer.text());
            assertEquals("sr_reason", answer.taskId());
        }
    }

    @Test
    void doneAtEofAfterEmptyEventsIsACompleteStream() throws Exception {
        String body = ": heartbeat\r\ndata:   \r\n" + chunk("done") + "data: [DONE]";
        try (StubServer server = answering(200, "text/event-stream", body)) {
            assertEquals("done", server.client().streamText(MODEL, INPUT, null).text());
            assertEquals(1, server.count("/jobs/stream"));
        }
    }

    @Test
    void nonObjectEventCannotSilentlyCompleteAPartialStream() throws Exception {
        String body = chunk("partial") + "data: []\n\ndata: [DONE]\n\n";
        try (StubServer server = answering(200, "text/event-stream", body)) {
            SparkRayStreamException failure = assertThrows(SparkRayStreamException.class,
                    () -> server.client().streamText(MODEL, INPUT, null));
            assertEquals(SparkRayErrorKind.STREAM_ERROR, failure.kind());
            assertEquals("partial", failure.partialText());
            assertEquals(1, server.count("/jobs/stream"));
        }
    }

    @Test
    void inlineFailureRedactsEchoedAuthorizationAndKeepsPartialText() throws Exception {
        String marker = "private-test-marker";
        String body = chunk("start") + "data: {\"error\":\"denied Bearer " + marker + "\"}\n\n";
        try (StubServer server = answering(200, "text/event-stream", body)) {
            SparkRayClient client = server.clientBuilder().apiKey(marker).build();
            SparkRayStreamException failure = assertThrows(SparkRayStreamException.class,
                    () -> client.streamText(MODEL, INPUT, null));
            assertTrue(failure.getMessage().contains("denied"));
            assertFalse(failure.toString().contains(marker));
            assertEquals("start", failure.partialText());
            assertEquals("sr_stream", failure.taskId());
            assertEquals(1, server.count("/jobs/stream"));
        }
    }

    @Test
    void streamRefusalDoesNotEchoAuthorizationOrGetRetried() throws Exception {
        String marker = "private-test-marker";
        String body = "{\"error\":{\"message\":\"denied " + marker + "\",\"code\":\"invalid_key\"}}";
        try (StubServer server = answering(503, "application/json", body)) {
            SparkRayClient client = server.clientBuilder().apiKey(marker).build();
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> client.streamText(MODEL, INPUT, null));
            assertEquals(503, failure.httpStatus());
            assertEquals("req_stream", failure.requestId());
            assertFalse(failure.describe().contains(marker));
            assertEquals(1, server.count("/jobs/stream"));
        }
    }
}
