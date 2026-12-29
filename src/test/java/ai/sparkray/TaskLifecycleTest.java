package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Quoting, task creation on the unified endpoints, polling, listing, purge and retry - the stretch
 * where money moves. Stub responses follow the contract byte for byte: {@code POST /v1/tasks}
 * answers 202 with a bare object and a top-level {@code taskId}, {@code /v1/*} failures are
 * {@code {"error":{...}}}, and {@code /api/v1/*} answers with the envelope.
 */
class TaskLifecycleTest {

    private static final ObjectMapper MAPPER = SparkRayClient.newObjectMapper();
    private static final String MODEL = "publisher/model-2.0/text-to-image";

    private static final String QUOTE = """
            {"serverTime":"2026-12-12T10:00:00Z","model":"publisher/model-2.0/text-to-image",
             "amountUsd":"0.050000000","amount":"0.050000000","currency":"USD","unit":"image",
             "quantity":"1","priceType":"estimate"}""";

    private static final String ACCEPTED = """
            {"taskId":"sr_1","id":"sr_1","model":"publisher/model-2.0/text-to-image","state":"queued",
             "estimatedCost":"0.050000000","createdAt":"2026-12-12T10:00:00Z"}""";

    private static CreateTaskRequest request() {
        return CreateTaskRequest.of(MODEL, Map.of("prompt", "a paper-cut city"));
    }

    private static String task(String state, boolean settled, String extra) {
        return "{\"taskId\":\"sr_1\",\"model\":\"" + MODEL + "\",\"state\":\"" + state + "\",\"cost\":\"0.050000000\","
                + "\"settled\":" + settled + ",\"createdAt\":\"2026-12-12T10:00:00Z\","
                + "\"deadlineAt\":\"2026-12-12T10:20:00Z\",\"contentState\":\"present\","
                + "\"retention\":{\"outputsExpireAt\":\"2027-01-11T10:00:00Z\","
                + "\"promptsExpireAt\":\"2027-01-11T10:00:00Z\",\"source\":\"platform\"}"
                + (extra == null ? "" : "," + extra) + "}";
    }

    private static String unifiedError(String type, String code, String message) {
        return "{\"error\":{\"message\":\"" + message + "\",\"type\":\"" + type + "\",\"code\":\"" + code
                + "\",\"param\":null}}";
    }

    private static void respond(HttpExchange exchange, int status, String body, Map<String, String> headers)
            throws IOException {
        headers.forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        StubServer.respond(exchange, status, body);
    }

    private static StubServer createAnswering(int status, String body, AtomicInteger attempts) throws IOException {
        return new StubServer().on("/v1/tasks", (request, exchange) -> {
            attempts.incrementAndGet();
            respond(exchange, status, body, Map.of("X-SparkRay-Request-Id", "req_unified", "Retry-After", "0"));
        });
    }

    // ── quote ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("the quote reads the contract's fields and sends only model and input")
    void quote() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/jobs/quote", QUOTE)) {
            TaskQuote quote = server.client().quote(request()
                    .withCallBackUrl("https://hooks.example.test/sparkray")
                    .withExpectedCost(new BigDecimal("0.01")));

            assertEquals("0.050000000", quote.amountUsd());
            assertEquals("0.050000000", quote.amount());
            assertEquals("USD", quote.currency());
            assertEquals("estimate", quote.priceType());
            assertEquals("1", quote.quantity());
            assertTrue(quote.maxAmount().isEmpty());
            assertTrue(quote.billingRoutes().isEmpty());

            JsonNode sent = MAPPER.readTree(server.last("/jobs/quote").body());
            assertEquals(2, sent.size(), "a quote prices model and input, nothing else: " + sent);
            assertEquals(MODEL, sent.get("model").asText());
            assertEquals("a paper-cut city", sent.get("input").get("prompt").asText());
        }
    }

    @Test
    @DisplayName("a quote that fails with 503 is pricing unavailable")
    void quotePricingUnavailable() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/jobs/quote", (request, exchange) ->
                respond(exchange, 503, "{\"code\":503,\"msg\":\"temporarily unavailable\",\"request_id\":\"req_q\"}",
                        Map.of("Retry-After", "0")))) {
            SparkRayApiException failure =
                    assertThrows(SparkRayApiException.class, () -> server.client().quote(request()));

            assertEquals(SparkRayErrorKind.PRICING_UNAVAILABLE, failure.kind());
            assertEquals("req_q", failure.requestId());
            assertEquals(3, server.count("/jobs/quote"), "a quote is read-only and retried twice by default");
        }
    }

    // ── create ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("createTask posts to /v1/tasks, reads the 202 bare object and generates an Idempotency-Key")
    void createUnified() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) ->
                StubServer.respond(exchange, 202, ACCEPTED))) {
            AcceptedTask accepted = server.client().createTask(request()
                    .withCallBackUrl("https://hooks.example.test/sparkray")
                    .withExpectedCost(new BigDecimal("0.000000045")), null);

            assertEquals("sr_1", accepted.taskId());
            assertEquals(TaskState.QUEUED, accepted.state());
            assertEquals(new BigDecimal("0.050000000"), accepted.estimatedCost());
            assertEquals(MODEL, accepted.model());
            assertFalse(accepted.pendingVerification());

            StubServer.Recorded sent = server.last("/v1/tasks");
            assertEquals("POST", sent.method());
            assertEquals("/v1/tasks", sent.path());
            String key = sent.header("Idempotency-Key");
            assertNotNull(key, "every create carries a key");
            assertEquals(key, UUID.fromString(key).toString());

            JsonNode body = MAPPER.readTree(sent.body());
            assertEquals("https://hooks.example.test/sparkray", body.get("webhookUrl").asText());
            assertFalse(body.has("callBackUrl"));
            assertFalse(body.has("quoteId"));
            assertTrue(body.get("expectedCost").isTextual(), "amounts travel as strings, never as JSON numbers");
            assertEquals("0.000000045", body.get("expectedCost").asText());
        }
    }

    @Test
    @DisplayName("a null webhook and expected cost are absent from the body")
    void nullFieldsOmitted() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) ->
                StubServer.respond(exchange, 202, ACCEPTED))) {
            server.client().createTask(request(), "idem-key-1");

            JsonNode body = MAPPER.readTree(server.last("/v1/tasks").body());
            assertFalse(body.has("webhookUrl"));
            assertFalse(body.has("expectedCost"));
            assertTrue(body.has("model"));
            assertTrue(body.has("input"));
            assertEquals("idem-key-1", server.last("/v1/tasks").header("Idempotency-Key"));
        }
    }

    @Test
    @DisplayName("a lost response is retried under the same key, and the server creates the task once")
    void duplicateSubmitCreatesOnce() throws Exception {
        Map<String, String> created = new ConcurrentHashMap<>();
        List<String> keys = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> {
            String key = request.header("Idempotency-Key");
            synchronized (keys) {
                keys.add(key);
            }
            boolean first = created.putIfAbsent(key, "sr_1") == null;
            if (first) {
                // The task is created, but the answer is lost on the way back.
                respond(exchange, 503, "", Map.of("Retry-After", "0"));
            } else {
                StubServer.respond(exchange, 202, ACCEPTED);
            }
        })) {
            AcceptedTask accepted = server.client().createTask(request(), null);

            assertEquals("sr_1", accepted.taskId());
            assertEquals(2, keys.size());
            assertEquals(keys.get(0), keys.get(1), "a retry of one create reuses its key");
            assertEquals(1, created.size(), "same key, same request: one task, one charge");
        }
    }

    @Test
    @DisplayName("a blank or over-long key is refused before any request; 255 characters is accepted")
    void idempotencyKeyBounds() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) ->
                StubServer.respond(exchange, 202, ACCEPTED))) {
            SparkRayClient client = server.client();

            assertThrows(IllegalArgumentException.class, () -> client.createTask(request(), "  "));
            assertThrows(IllegalArgumentException.class, () -> client.createTask(request(), "a\nb"));
            assertThrows(IllegalArgumentException.class, () -> client.createTask(request(), "k".repeat(256)));
            assertEquals(0, server.recorded().size());

            client.createTask(request(), "k".repeat(255));
            assertEquals("k".repeat(255), server.last("/v1/tasks").header("Idempotency-Key"));
        }
    }

    // ── both error dialects ─────────────────────────────────────────────

    @Test
    @DisplayName("a /v1 error is parsed into status, type, code, message and request ID, and refined by message")
    void unifiedErrorDialect() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (StubServer server = createAnswering(402,
                unifiedError("api_error", "task_creation_failed", "insufficient balance"), attempts)) {
            SparkRayApiException failure =
                    assertThrows(SparkRayApiException.class, () -> server.client().createTask(request(), null));

            assertEquals(402, failure.httpStatus());
            assertEquals(0, failure.businessCode());
            assertEquals("api_error", failure.errorType().orElseThrow());
            assertEquals("task_creation_failed", failure.errorCode().orElseThrow());
            assertEquals("insufficient balance", failure.getMessage());
            assertEquals("req_unified", failure.requestId());
            assertEquals(SparkRayErrorKind.INSUFFICIENT_BALANCE, failure.kind());
            assertEquals(1, attempts.get(), "a 402 is never retried");
        }
    }

    @Test
    @DisplayName("409 price changed, 409 idempotency conflict and 429 too many active tasks are typed and not retried")
    void unifiedConflictsAndConcurrency() throws Exception {
        Object[][] cases = {
            {409, "review the updated price", SparkRayErrorKind.PRICE_CHANGED},
            {409, "use a new idempotency key for a different request", SparkRayErrorKind.IDEMPOTENCY_CONFLICT},
            {429, "too many active tasks, wait for a running task to finish", SparkRayErrorKind.CONCURRENCY_LIMIT},
            {503, "pricing is temporarily unavailable; please retry shortly", SparkRayErrorKind.PRICING_UNAVAILABLE},
        };
        for (Object[] c : cases) {
            AtomicInteger attempts = new AtomicInteger();
            int status = (Integer) c[0];
            try (StubServer server = createAnswering(status,
                    unifiedError("api_error", "task_creation_failed", (String) c[1]), attempts)) {
                SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                        () -> server.client().createTask(request(), null));

                assertEquals(c[2], failure.kind(), (String) c[1]);
                assertEquals(status == 503 ? 3 : 1, attempts.get(), (String) c[1]);
            }
        }
    }

    @Test
    @DisplayName("401, 403, 404 and 429 rate limit map from the unified error.code")
    void unifiedCodes() throws Exception {
        Object[][] cases = {
            {401, "authentication_error", "invalid_api_key", SparkRayErrorKind.AUTHENTICATION, 1},
            {403, "permission_error", "forbidden", SparkRayErrorKind.PERMISSION, 1},
            {404, "invalid_request_error", "not_found", SparkRayErrorKind.NOT_FOUND, 1},
            {429, "rate_limit_error", "rate_limit_exceeded", SparkRayErrorKind.RATE_LIMIT, 3},
        };
        for (Object[] c : cases) {
            AtomicInteger attempts = new AtomicInteger();
            try (StubServer server = createAnswering((Integer) c[0],
                    unifiedError((String) c[1], (String) c[2], "refused"), attempts)) {
                SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                        () -> server.client().getTask("sr_1"));

                assertEquals(c[3], failure.kind(), (String) c[2]);
                assertEquals(c[4], attempts.get(), (String) c[2]);
            }
        }
    }

    @Test
    @DisplayName("job-surface business codes are typed, and 42901 is surfaced at once despite HTTP 429")
    void jobDialect() throws Exception {
        Object[][] cases = {
            {402, 40201, SparkRayErrorKind.INSUFFICIENT_BALANCE},
            {402, 40202, SparkRayErrorKind.SPEND_CAP_EXCEEDED},
            {403, 40301, SparkRayErrorKind.MODEL_NOT_ALLOWED},
            {409, 40901, SparkRayErrorKind.PRICE_CHANGED},
            {429, 42901, SparkRayErrorKind.CONCURRENCY_LIMIT},
        };
        for (Object[] c : cases) {
            int status = (Integer) c[0];
            int code = (Integer) c[1];
            try (StubServer server = new StubServer().on("/api/v1/jobs/retry", (request, exchange) ->
                    respond(exchange, status, "{\"code\":" + code + ",\"msg\":\"refused\",\"request_id\":\"req_job\"}",
                            Map.of("Retry-After", "0")))) {
                SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                        () -> server.client().retryTask("sr_1", null));

                assertEquals(c[2], failure.kind());
                assertEquals(code, failure.businessCode());
                assertEquals("req_job", failure.requestId());
                assertEquals(1, server.count("/jobs/retry"), "code " + code + " is never retried");
            }
        }
    }

    @Test
    @DisplayName("a Retry-After above 60 seconds is surfaced instead of slept through")
    void longRetryAfterSurfaces() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) ->
                respond(exchange, 503, unifiedError("api_error", "unavailable", "temporarily unavailable"),
                        Map.of("Retry-After", "120")))) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().getTask("sr_1"));

            assertEquals(Duration.ofSeconds(120), failure.retryAfter().orElseThrow());
            assertEquals(1, server.recorded().size());
        }
    }

    // ── read, wait, list, purge, retry ──────────────────────────────────

    @Test
    @DisplayName("getTask reads /v1/tasks/{id}; review_pending is not a failure and not terminal")
    void reviewPending() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                StubServer.respond(exchange, 200, task("queued", false, "\"errorCode\":\"review_pending\"")))) {
            TaskRecord record = server.client().getTask("sr_1");

            assertEquals("/v1/tasks/sr_1", server.last("/v1/tasks/").path());
            assertTrue(record.reviewPending());
            assertFalse(record.terminal());
            assertTrue(record.failure().isEmpty(), "being verified is not a failure");
            assertEquals(TaskErrorCode.REVIEW_PENDING, record.errorCode());
        }
    }

    @Test
    @DisplayName("the wait polls through review_pending and a transient 503 to the terminal record")
    void waitThroughReviewAndTransientFailure() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = polls.incrementAndGet();
            if (n == 1) {
                StubServer.respond(exchange, 200, task("queued", false, "\"errorCode\":\"review_pending\""));
            } else if (n <= 4) {
                // Three 503s in a row exhaust one getTask's retries; the wait keeps going.
                respond(exchange, 503, unifiedError("api_error", "unavailable", "unavailable"),
                        Map.of("Retry-After", "0"));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, "\"completedAt\":\"2026-12-12T10:01:00Z\""));
            }
        })) {
            TaskRecord done = server.client().waitForTerminal("sr_1");

            assertTrue(done.succeeded());
            assertTrue(done.settled());
            assertEquals(5, polls.get());
        }
    }

    @Test
    @DisplayName("giving up on the wait names the task and hands back the last record")
    void waitTimeoutCarriesTheTaskId() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                StubServer.respond(exchange, 200, task("running", false, null)))) {
            SparkRayWaitTimeoutException timedOut = assertThrows(SparkRayWaitTimeoutException.class,
                    () -> server.client().waitForTerminal("sr_1", Duration.ofMillis(1500)));

            assertEquals("sr_1", timedOut.taskId());
            assertEquals(SparkRayErrorKind.WAIT_TIMEOUT, timedOut.kind());
            assertEquals(TaskState.RUNNING, timedOut.lastObserved().orElseThrow().state());
        }
    }

    @Test
    @DisplayName("a non-transient poll failure ends the wait at once")
    void waitStopsOnNotFound() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                StubServer.respond(exchange, 404, unifiedError("invalid_request_error", "not_found", "not found")))) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().waitForTerminal("sr_gone"));

            assertEquals(SparkRayErrorKind.NOT_FOUND, failure.kind());
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    @DisplayName("listTasks reads the unified list shape, and listAllTasks follows next_cursor to the end")
    void listAndWalk() throws Exception {
        String one = task("succeeded", true, null);
        String two = one.replace("sr_1", "sr_2");
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> {
            boolean second = request.path().contains("cursor=c2");
            String body = second
                    ? "{\"object\":\"list\",\"data\":[" + two + "],\"has_more\":false,\"next_cursor\":\"\"}"
                    : "{\"object\":\"list\",\"data\":[" + one + "],\"has_more\":true,\"next_cursor\":\"c2\"}";
            StubServer.respond(exchange, 200, body);
        })) {
            SparkRayClient client = server.client();
            TaskPage first = client.listTasks(TaskFilter.all().withLimit(1));

            assertEquals(List.of("sr_1"), first.taskIds());
            assertTrue(first.hasMore());
            assertEquals("c2", first.nextCursor());
            assertTrue(server.first("/v1/tasks").path().startsWith("/v1/tasks?"));
            assertTrue(server.first("/v1/tasks").path().contains("limit=1"));

            TaskPage last = client.listTasks(TaskFilter.all().withCursor("c2"));
            assertFalse(last.hasMore());
            assertNull(last.nextCursor(), "an empty next_cursor means there is no next page");

            List<String> all = new ArrayList<>();
            for (TaskSummary summary : client.listAllTasks(TaskFilter.all())) {
                all.add(summary.taskId());
            }
            assertEquals(List.of("sr_1", "sr_2"), all);
        }
    }

    @Test
    @DisplayName("purge is DELETE /v1/tasks/{id}/content and keeps billing")
    void purge() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                StubServer.respond(exchange, 200, """
                        {"taskId":"sr_1","contentState":"purged","contentRemovedBy":"user",
                         "purgedAt":"2026-12-12T11:00:00Z","billingRetained":true,"mediaDeletionPending":false}""")))
        {
            PurgeResult result = server.client().purgeTask("sr_1");

            StubServer.Recorded sent = server.last("/v1/tasks/");
            assertEquals("DELETE", sent.method());
            assertEquals("/v1/tasks/sr_1/content", sent.path());
            assertFalse(sent.hasHeader("Idempotency-Key"));
            assertEquals("purged", result.contentState());
            assertTrue(result.billingRetained());
        }
    }

    @Test
    @DisplayName("retryTask names its source task, always carries a key and sends expectedCost as a string")
    void retryTask() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/jobs/retry",
                "{\"taskId\":\"sr_2\",\"sourceTaskId\":\"sr_1\",\"state\":\"queued\",\"estimatedCost\":\"0.05\"}")) {
            AcceptedTask retried = server.client().retryTask("sr_1", null, new BigDecimal("0.050000000"));

            assertEquals("sr_2", retried.taskId());
            assertEquals("sr_1", retried.sourceTask().orElseThrow());
            StubServer.Recorded sent = server.last("/jobs/retry");
            assertNotNull(sent.header("Idempotency-Key"));
            JsonNode body = MAPPER.readTree(sent.body());
            assertEquals("sr_1", body.get("taskId").asText());
            assertEquals("0.050000000", body.get("expectedCost").asText());
            assertThrows(IllegalArgumentException.class,
                    () -> server.client().retryTask("sr_1", null, BigDecimal.ZERO));
        }
    }

    // ── the guarded run ─────────────────────────────────────────────────

    private static StubServer runServer(String quote, int createStatus, String createBody, String finalState)
            throws IOException {
        return new StubServer()
                .onData("/api/v1/jobs/quote", quote)
                .on("/v1/tasks", (request, exchange) -> {
                    if ("POST".equals(request.method())) {
                        StubServer.respond(exchange, createStatus, createBody);
                    } else {
                        StubServer.respond(exchange, 200, task(finalState, true,
                                "failed".equals(finalState)
                                        ? "\"errorCode\":\"generation_failed\",\"errorMessage\":\"no result\""
                                        : null));
                    }
                });
    }

    private static long creates(StubServer server) {
        return server.recorded().stream()
                .filter(r -> "POST".equals(r.method()) && r.path().equals("/v1/tasks"))
                .count();
    }

    @Test
    @DisplayName("run quotes, checks, creates with expectedCost exactly as quoted, and waits")
    void runUsableQuote() throws Exception {
        try (StubServer server = runServer(QUOTE, 202, ACCEPTED, "succeeded")) {
            TaskRecord done = server.client().run(request(), new BigDecimal("0.10"));

            assertTrue(done.succeeded());
            assertEquals(1, creates(server));
            JsonNode body = MAPPER.readTree(server.first("/v1/tasks").body());
            assertEquals("0.050000000", body.get("expectedCost").asText());
            assertTrue(server.recorded().get(0).path().endsWith("/jobs/quote"), "the free quote comes first");
        }
    }

    @Test
    @DisplayName("run fails closed on a missing, empty, zero, negative or malformed amount: nothing is created")
    void runFailsClosed() throws Exception {
        String[] quotes = {
            "{\"model\":\"m\",\"currency\":\"USD\"}",
            "{\"model\":\"m\",\"amountUsd\":\"\",\"amount\":\"\"}",
            "{\"model\":\"m\",\"amountUsd\":\"0\",\"amount\":\"0\"}",
            "{\"model\":\"m\",\"amountUsd\":\"-0.05\",\"amount\":\"-0.05\"}",
            "{\"model\":\"m\",\"amountUsd\":\"abc\",\"amount\":\"abc\"}",
        };
        for (String quote : quotes) {
            try (StubServer server = runServer(quote, 202, ACCEPTED, "succeeded")) {
                SparkRaySpendGuardException refused = assertThrows(SparkRaySpendGuardException.class,
                        () -> server.client().run(request(), new BigDecimal("1")));

                assertEquals(SparkRayErrorKind.QUOTE_UNUSABLE, refused.kind(), quote);
                assertEquals(0, creates(server), quote);
            }
        }
    }

    @Test
    @DisplayName("run refuses a worst case above the ceiling, using maxAmountUsd when it is higher")
    void runOverCeiling() throws Exception {
        String quote = QUOTE.replace("\"priceType\":\"estimate\"", "\"priceType\":\"estimate\",\"maxAmountUsd\":\"0.200000000\"");
        try (StubServer server = runServer(quote, 202, ACCEPTED, "succeeded")) {
            SparkRaySpendGuardException refused = assertThrows(SparkRaySpendGuardException.class,
                    () -> server.client().run(request(), new BigDecimal("0.10")));

            assertEquals(SparkRayErrorKind.BUDGET_EXCEEDED, refused.kind());
            assertEquals(new BigDecimal("0.200000000"), refused.worstCaseUsd().orElseThrow());
            assertEquals(0, creates(server));
        }
    }

    @Test
    @DisplayName("run stops on a 503 quote: a guard that cannot be evaluated blocks the spend")
    void runPricingUnavailable() throws Exception {
        try (StubServer server = new StubServer()
                .on("/api/v1/jobs/quote", (request, exchange) -> respond(exchange, 503,
                        "{\"code\":503,\"msg\":\"pricing unavailable\"}", Map.of("Retry-After", "0")))
                .on("/v1/tasks", (request, exchange) -> StubServer.respond(exchange, 202, ACCEPTED))) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().run(request(), new BigDecimal("1")));

            assertEquals(SparkRayErrorKind.PRICING_UNAVAILABLE, failure.kind());
            assertEquals(0, creates(server));
        }
    }

    @Test
    @DisplayName("run raises price changed on the create's 409 and never resubmits")
    void runPriceChanged() throws Exception {
        try (StubServer server = runServer(QUOTE, 409,
                unifiedError("api_error", "task_creation_failed", "review the updated price"), "succeeded")) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().run(request(), new BigDecimal("1")));

            assertEquals(SparkRayErrorKind.PRICE_CHANGED, failure.kind());
            assertEquals(1, creates(server), "never auto-resubmit at a higher price");
        }
    }

    @Test
    @DisplayName("run raises task failed with the record's code, message and settlement")
    void runTaskFailed() throws Exception {
        try (StubServer server = runServer(QUOTE, 202, ACCEPTED, "failed")) {
            SparkRayTaskFailedException failed = assertThrows(SparkRayTaskFailedException.class,
                    () -> server.client().run(request(), new BigDecimal("1")));

            assertEquals("sr_1", failed.taskId());
            assertEquals(SparkRayErrorKind.TASK_FAILED, failed.kind());
            assertEquals(TaskErrorCode.GENERATION_FAILED, failed.errorCode().orElseThrow());
            assertEquals("no result", failed.errorMessage().orElseThrow());
            assertTrue(failed.settled());
        }
    }

    @Test
    @DisplayName("run refuses a missing or non-positive ceiling before any request")
    void runNeedsACeiling() throws Exception {
        try (StubServer server = runServer(QUOTE, 202, ACCEPTED, "succeeded")) {
            SparkRayClient client = server.client();

            assertThrows(NullPointerException.class, () -> client.run(request(), null));
            assertThrows(IllegalArgumentException.class, () -> client.run(request(), BigDecimal.ZERO));
            assertEquals(0, server.recorded().size());
        }
    }

    // ── E-01 polling, Retry-After, jitter, custom intervals & poll hints ──

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant start) {
            this.current = new AtomicReference<>(start);
        }

        void advanceMillis(long millis) {
            current.updateAndGet(now -> now.plusMillis(millis));
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    @DisplayName("waitForTerminal disables inner getTask retries (zero 3x amplification on 429/503)")
    void waitZeroInnerRetryAmplification() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                StubServer.respond(exchange, 429, unifiedError("rate_limit_error", "rate_limit_exceeded", "slow down"));
            } else if (n == 2) {
                StubServer.respond(exchange, 503, unifiedError("api_error", "unavailable", "unavailable"));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .maxRetries(2)
                    .clock(clock)
                    .randomSupplier(() -> 0.5d)
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_1", Duration.ofMinutes(5));
            assertTrue(done.succeeded());
            assertEquals(3, calls.get(), "exactly 1 HTTP request per poll attempt (no 3x inner retry amplification)");
            assertEquals(2, sleeps.size());
        }
    }

    @Test
    @DisplayName("waitForTerminal honors Retry-After (seconds and HTTP-date) with +0..25% positive jitter")
    void waitHonorsRetryAfterWithPositiveJitter() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME
                .withZone(ZoneOffset.UTC)
                .format(clock.instant().plusSeconds(150 + 40));

        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(exchange, 429, unifiedError("rate_limit_error", "rate_limit_exceeded", "slow down"),
                        Map.of("Retry-After", "120"));
            } else if (n == 2) {
                respond(exchange, 503, unifiedError("api_error", "unavailable", "unavailable"),
                        Map.of("Retry-After", httpDate));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .maxRetries(2)
                    .clock(clock)
                    .randomSupplier(() -> 1.0d) // +25% positive jitter
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_1", Duration.ofMinutes(10));
            assertTrue(done.succeeded());
            assertEquals(3, calls.get());
            assertEquals(List.of(150_000L, 50_000L), sleeps, "Retry-After 120s and HTTP-date 40s honored with +25% jitter");
        }
    }

    @Test
    @DisplayName("waitForTerminal backs off progressively 2s..20s, applies jitter after clamping, and honors custom intervals")
    void waitProgressiveBackoffJitterAndCustomIntervals() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            StubServer.respond(exchange, 200, n <= 8 ? task("running", false, null) : task("succeeded", true, null));
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .clock(clock)
                    .randomSupplier(() -> 0.5d)
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_1", Duration.ofMinutes(10));
            assertTrue(done.succeeded());
            assertEquals(List.of(2000L, 3000L, 4500L, 6750L, 10125L, 15188L, 20000L, 20000L), sleeps);
        }

        // Non-clamped jitter at high attempt counts: random=0.0 -> 15000ms, random=1.0 -> 25000ms.
        long[] lastDelays = new long[2];
        double[] randoms = {0.0d, 1.0d};
        for (int i = 0; i < 2; i++) {
            MutableClock c = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
            AtomicInteger polls = new AtomicInteger();
            List<Long> recorded = new ArrayList<>();
            double r = randoms[i];
            try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
                int n = polls.incrementAndGet();
                StubServer.respond(exchange, 200, n <= 8 ? task("running", false, null) : task("succeeded", true, null));
            })) {
                SparkRayClient client = SparkRayClient.builder()
                        .apiKey("sk-sr-0123456789abcdef")
                        .baseUrl(server.baseUrl())
                        .clock(c)
                        .randomSupplier(() -> r)
                        .sleeper(ms -> {
                            recorded.add(ms);
                            c.advanceMillis(ms);
                        })
                        .build();
                client.waitForTerminal("sr_1", Duration.ofMinutes(10));
                lastDelays[i] = recorded.get(recorded.size() - 1);
            }
        }
        assertEquals(15_000L, lastDelays[0]);
        assertEquals(25_000L, lastDelays[1]);

        // Custom pollInterval(initial, max) is strictly honored.
        MutableClock customClock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger customPolls = new AtomicInteger();
        List<Long> customSleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = customPolls.incrementAndGet();
            StubServer.respond(exchange, 200, n <= 3 ? task("running", false, null) : task("succeeded", true, null));
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .pollInterval(Duration.ofMillis(500), Duration.ofMillis(1000))
                    .clock(customClock)
                    .randomSupplier(() -> 0.5d)
                    .sleeper(ms -> {
                        customSleeps.add(ms);
                        customClock.advanceMillis(ms);
                    })
                    .build();
            client.waitForTerminal("sr_1", Duration.ofMinutes(1));
            assertEquals(List.of(500L, 750L, 1000L), customSleeps);
        }
    }

    @Test
    @DisplayName("waitForTerminal honors X-SparkRay-Poll-After-Ms clamped to 500ms..30s with jitter")
    void waitHonorsPollAfterHintHeader() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        String[] hints = {"100", "8000", "99999", "invalid"};
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n <= hints.length) {
                respond(exchange, 200, task("running", false, null),
                        Map.of("X-SparkRay-Poll-After-Ms", hints[n - 1]));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .clock(clock)
                    .randomSupplier(() -> 1.0d) // +15% on hint, +25% on fallback
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_1", Duration.ofMinutes(10));
            assertTrue(done.succeeded());
            assertEquals(List.of(575L, 9200L, 34500L, 8438L), sleeps);
        }
    }

    @Test
    @DisplayName("explicit pollInterval ignores X-SparkRay-Poll-After-Ms while still obeying Retry-After")
    void explicitPollIntervalIgnoresHintButHonorsRetryAfter() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(exchange, 200, task("running", false, null),
                        Map.of("X-SparkRay-Poll-After-Ms", "12000"));
            } else if (n == 2) {
                respond(exchange, 429, unifiedError("rate_limit_error", "rate_limit_exceeded", "slow down"),
                        Map.of("Retry-After", "5"));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .pollInterval(Duration.ofMillis(500), Duration.ofMillis(1000))
                    .clock(clock)
                    .randomSupplier(() -> 1.0d)
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_1", Duration.ofMinutes(1));
            assertTrue(done.succeeded());
            // Poll 1 ignores 12s hint: 500ms * 1.25 = 625ms. Poll 2 obeys 429 Retry-After: 5s * 1.25 = 6250ms.
            assertEquals(List.of(625L, 6250L), sleeps);
        }
    }

    @Test
    @DisplayName("waitForTerminal polls through transient HTML 502/503/504 pages honoring Retry-After")
    void waitPollsThroughTransientHtmlGatewayErrors() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(exchange, 502, "<html><body>Bad Gateway</body></html>",
                        Map.of("Content-Type", "text/html"));
            } else if (n == 2) {
                respond(exchange, 503, "<html><body>Service Unavailable</body></html>",
                        Map.of("Content-Type", "text/html", "Retry-After", "30"));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .maxRetries(2)
                    .clock(clock)
                    .randomSupplier(() -> 1.0d)
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            TaskRecord done = client.waitForTerminal("sr_html", Duration.ofMinutes(5));
            assertTrue(done.succeeded());
            assertEquals(3, calls.get());
            assertEquals(37_500L, sleeps.get(1), "503 HTML Retry-After: 30 must be honored with +25% jitter");
        }

        // Non-retryable HTML 200 (e.g. captive portal) still fails fast with SparkRayProtocolException.
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                respond(exchange, 200, "<html>captive portal</html>", Map.of("Content-Type", "text/html")))) {
            assertThrows(SparkRayProtocolException.class,
                    () -> server.client().waitForTerminal("sr_portal", Duration.ofSeconds(10)));
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    @DisplayName("huge Retry-After and X-SparkRay-Poll-After-Ms values clamp safely without overflow")
    void hugeHeadersClampWithoutOverflow() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T10:00:00Z"));
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                respond(exchange, 200, task("running", false, null),
                        Map.of("X-SparkRay-Poll-After-Ms", "99999999999999999999"));
            } else if (n == 2) {
                respond(exchange, 429, unifiedError("rate_limit_error", "rate_limit_exceeded", "slow down"),
                        Map.of("Retry-After", "99999999999999999999"));
            } else {
                StubServer.respond(exchange, 200, task("succeeded", true, null));
            }
        })) {
            SparkRayClient client = SparkRayClient.builder()
                    .apiKey("sk-sr-0123456789abcdef")
                    .baseUrl(server.baseUrl())
                    .clock(clock)
                    .randomSupplier(() -> 0.0d)
                    .sleeper(ms -> {
                        sleeps.add(ms);
                        clock.advanceMillis(ms);
                    })
                    .build();

            assertThrows(SparkRayWaitTimeoutException.class,
                    () -> client.waitForTerminal("sr_huge", Duration.ofSeconds(60)));
            // Poll 1: huge poll hint clamped to 30_000ms (with random=0 -> 30_000ms).
            // Poll 2: huge Retry-After clamped cleanly and bounded by remaining 30_000ms budget without overflow.
            assertEquals(List.of(30_000L, 30_000L), sleeps);
        }
    }

    @Test
    void taskIdStaysInOnePathSegmentAfterBaseNormalization() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                StubServer.respond(exchange, 200, task("running", false, null)))) {
            SparkRayClient client = server.clientBuilder().baseUrl(server.baseUrl() + "///").build();
            client.getTask("a/b +%?#");
            assertEquals("/v1/tasks/a%2Fb%20%2B%25%3F%23", server.first("/v1/tasks/").path());
        }
    }

    @Test
    void retryReusesKeyAndPreciseCostAcrossThrottleAndBadGateway() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        try (StubServer server = new StubServer().on("/api/v1/jobs/retry", (request, exchange) -> {
            switch (calls.incrementAndGet()) {
                case 1 -> respond(exchange, 429, "{\"code\":429,\"msg\":\"later\"}", Map.of("Retry-After", "2"));
                case 2 -> StubServer.respond(exchange, 502, "<html>bad gateway</html>");
                default -> StubServer.respond(exchange, 200, StubServer.envelope(ACCEPTED));
            }
        })) {
            SparkRayClient client = server.clientBuilder().randomSupplier(() -> 0.0d).sleeper(sleeps::add).build();
            assertEquals("sr_1", client.retryTask("source", null, new BigDecimal("0.050000000")).taskId());
            assertEquals(3, calls.get());
            assertEquals(2, sleeps.size());
            assertEquals(2000L, sleeps.get(0).longValue());
            StubServer.Recorded first = server.first("/jobs/retry");
            assertFalse(first.header("Idempotency-Key").isBlank());
            assertEquals("0.050000000", MAPPER.readTree(first.body()).path("expectedCost").asText());
            for (StubServer.Recorded attempt : server.recorded()) {
                assertEquals(first.header("Idempotency-Key"), attempt.header("Idempotency-Key"));
                assertEquals(first.body(), attempt.body());
            }
        }
    }

    @Test
    void unreadableGatewayErrorRespectsRetryAfterAndRequestBudget() throws Exception {
        for (String retryAfter : List.of("120", "15", "9")) {
            List<Long> sleeps = new ArrayList<>();
            try (StubServer server = new StubServer().on("/v1/tasks/", (request, exchange) ->
                    respond(exchange, 503, "<html>busy</html>", Map.of("Retry-After", retryAfter)))) {
                SparkRayClient client = server.clientBuilder()
                        .requestTimeout(Duration.ofSeconds(10)).randomSupplier(() -> 1.0d).sleeper(sleeps::add).build();
                SparkRayProtocolException failure = assertThrows(SparkRayProtocolException.class,
                        () -> client.getTask("t"));
                assertEquals(503, failure.httpStatus());
                assertEquals(Duration.ofSeconds(Long.parseLong(retryAfter)), failure.retryAfter().orElseThrow());
                assertTrue(sleeps.isEmpty());
                assertEquals(1, server.recorded().size());
            }
        }
    }

    @Test
    void diagnosticsRedactEchoedAuthorizationAcrossErrorDialects() throws Exception {
        String marker = "private-test-marker";
        try (StubServer server = new StubServer()
                .on("/v1/tasks/", (request, exchange) ->
                        respond(exchange, 401, unifiedError("auth", "invalid_key", "denied " + request.header("Authorization")),
                                Map.of("X-SparkRay-Request-Id", "req-one")))
                .on("/api/v1/jobs/retry", (request, exchange) -> StubServer.respond(exchange, 403,
                        "{\"code\":403,\"msg\":\"denied " + marker + "\",\"request_id\":\"" + marker
                                + "\",\"data\":{\"reason\":\"" + marker + "\"}}"))) {
            SparkRayClient client = server.clientBuilder().apiKey(marker).build();
            SparkRayApiException unified = assertThrows(SparkRayApiException.class, () -> client.getTask("t"));
            SparkRayApiException job = assertThrows(SparkRayApiException.class, () -> client.retryTask("t", "once"));
            assertEquals("req-one", unified.requestId());
            assertEquals(403, job.httpStatus());
            for (SparkRayApiException failure : List.of(unified, job)) {
                assertTrue(failure.getMessage().contains("denied"));
                assertFalse(failure.toString().contains(marker));
                assertFalse(failure.describe().contains(marker));
            }
            assertEquals(2, server.recorded().size());
        }
    }
}
