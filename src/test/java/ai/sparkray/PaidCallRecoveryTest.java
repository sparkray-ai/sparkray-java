package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A paid call that fails has to leave the caller enough to recover without paying again: the task ID
 * once there is a task, and the idempotency key from the moment the create is sent.
 */
class PaidCallRecoveryTest {

    private static final BigDecimal CEILING = new BigDecimal("0.50");
    private static final String QUOTE = "{\"model\":\"m\",\"amountUsd\":\"0.050000000\",\"currency\":\"USD\"}";
    private static final String ACCEPTED =
            "{\"taskId\":\"sr_1\",\"model\":\"m\",\"state\":\"queued\",\"estimatedCost\":\"0.050000000\"}";

    private static CreateTaskRequest request() {
        return CreateTaskRequest.of("m", Map.of("prompt", "a paper-cut city"));
    }

    private static String task(String state) {
        return "{\"taskId\":\"sr_1\",\"model\":\"m\",\"state\":\"" + state + "\",\"cost\":\"0\",\"settled\":true}";
    }

    private static String error(String code, String message) {
        return "{\"error\":{\"message\":\"" + message + "\",\"type\":\"api_error\",\"code\":\"" + code + "\"}}";
    }

    private record Answer(int status, String body, Map<String, String> headers) {
        Answer(int status, String body) {
            this(status, body, Map.of());
        }
    }

    /** The connection closes without an answer. */
    private static final Answer DROPPED = new Answer(0, "");

    /** Quotes, accepts one task and answers every poll with {@code poll}. */
    private static StubServer accepting(Answer poll) throws IOException {
        return new StubServer().onData("/api/v1/jobs/quote", QUOTE)
                .on("/v1/tasks", (sent, exchange) -> {
                    if (sent.method().equals("POST")) {
                        StubServer.respond(exchange, 202, ACCEPTED);
                    } else {
                        StubServer.respond(exchange, poll.status(), poll.body());
                    }
                });
    }

    /** Answers the creates with these, in order. */
    private static StubServer creating(String path, List<Answer> answers) throws IOException {
        AtomicInteger next = new AtomicInteger();
        return new StubServer().on(path, (sent, exchange) -> {
            Answer answer = answers.get(next.getAndIncrement());
            if (answer == DROPPED) {
                exchange.close();
                return;
            }
            answer.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
            StubServer.respond(exchange, answer.status(), answer.body());
        });
    }

    private static void assertNamesTheTask(StubServer server, SparkRayException failure) {
        assertEquals("sr_1", failure.taskId());
        assertFalse(failure.idempotencyKey().isEmpty());
        assertEquals(server.first("/v1/tasks").header("Idempotency-Key"), failure.idempotencyKey());
        assertEquals(1, server.recorded().stream()
                .filter(sent -> sent.method().equals("POST") && sent.path().equals("/v1/tasks")).count());
    }

    // ── after acceptance ────────────────────────────────────────────────

    @Test
    @DisplayName("run names the task when a poll is refused or unreadable, and keeps the exception type")
    void runNamesTheTaskWhenAPollIsRejected() throws Exception {
        record Case(Answer poll, Class<? extends SparkRayException> type, SparkRayErrorKind kind) { }
        for (Case expected : List.of(
                new Case(new Answer(403, error("forbidden", "operation not available to this API key")),
                        SparkRayApiException.class, SparkRayErrorKind.PERMISSION),
                new Case(new Answer(401, error("invalid_api_key", "invalid API key")),
                        SparkRayApiException.class, SparkRayErrorKind.AUTHENTICATION),
                new Case(new Answer(200, "[]"), SparkRayProtocolException.class, SparkRayErrorKind.PROTOCOL),
                new Case(new Answer(200, "{\"taskId\":\"sr_1\",\"state\":\"running\",\"createdAt\":\"yesterday\"}"),
                        SparkRayProtocolException.class, SparkRayErrorKind.PROTOCOL),
                new Case(new Answer(200, task("paused")), SparkRayApiException.class, SparkRayErrorKind.OTHER))) {
            try (StubServer server = accepting(expected.poll())) {
                SparkRayException failure = assertThrows(SparkRayException.class,
                        () -> server.client().run(request(), CEILING));

                assertInstanceOf(expected.type(), failure);
                assertEquals(expected.kind(), failure.kind());
                assertNamesTheTask(server, failure);
                assertTrue(failure.getMessage().contains("task sr_1 was created and is billed normally"),
                        failure.getMessage());
                assertTrue(failure.getMessage().contains("do not resubmit"), failure.getMessage());
            }
        }
    }

    @Test
    @DisplayName("an interrupted run names the task and leaves the interrupt flag set")
    void interruptedRunNamesTheTask() throws Exception {
        try (StubServer server = accepting(new Answer(200, task("running")))) {
            SparkRayClient client = server.clientBuilder().pollInterval(Duration.ofSeconds(30), Duration.ofSeconds(30))
                    .build();
            AtomicReference<SparkRayException> failure = new AtomicReference<>();
            AtomicReference<Boolean> flag = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                failure.set(assertThrows(SparkRayException.class, () -> client.run(request(), CEILING)));
                flag.set(Thread.currentThread().isInterrupted());
            });
            worker.start();
            for (int i = 0; i < 500 && server.count("/v1/tasks/sr_1") == 0; i++) {
                Thread.sleep(10);
            }
            worker.interrupt();
            worker.join(10_000);

            assertInstanceOf(SparkRayTransportException.class, failure.get());
            assertInstanceOf(InterruptedException.class, failure.get().getCause());
            assertTrue(flag.get(), "the interrupt must stay visible to the caller");
            assertNamesTheTask(server, failure.get());
        }
    }

    @Test
    @DisplayName("a wait timeout and a failed task carry the key next to the task ID they already had")
    void existingTaskExceptionsGainTheKey() throws Exception {
        try (StubServer server = accepting(new Answer(200, task("running")))) {
            SparkRayClient client = server.clientBuilder().waitTimeout(Duration.ofMillis(1200)).build();
            SparkRayWaitTimeoutException late = assertThrows(SparkRayWaitTimeoutException.class,
                    () -> client.run(request(), CEILING));
            assertNamesTheTask(server, late);
        }
        try (StubServer server = accepting(new Answer(200, task("failed")))) {
            SparkRayTaskFailedException failed = assertThrows(SparkRayTaskFailedException.class,
                    () -> server.client().run(request(), CEILING, "order-7"));
            assertNamesTheTask(server, failed);
            assertEquals("order-7", failed.idempotencyKey());
            assertEquals("task sr_1 ended failed", failed.getMessage());
        }
        try (StubServer server = accepting(new Answer(200, "{\"state\":\"failed\"}"))) {
            SparkRayTaskFailedException failed = assertThrows(SparkRayTaskFailedException.class,
                    () -> server.client().run(request(), CEILING));
            assertNamesTheTask(server, failed);
        }
    }

    // ── the create itself ───────────────────────────────────────────────

    @Test
    @DisplayName("every failed create reports its key; only an unclear one says the task may exist")
    void failedCreatesReportTheirKey() throws Exception {
        // The service names the task before it knows whether it will be accepted, so a refusal can
        // carry the ID of a task that was never charged.
        Answer down = new Answer(503, error("task_creation_failed", "this model is temporarily unavailable"),
                Map.of("X-SparkRay-Task-Id", "sr_rejected"));
        Answer slowDown = new Answer(429, error("rate_limit_exceeded", "rate limit exceeded"), Map.of("Retry-After", "120"));
        Answer poor = new Answer(402, error("insufficient_balance", "Your balance is too low for this request."));
        record Case(String name, List<Answer> answers, SparkRayErrorKind kind, boolean unknown, String taskId) { }
        for (Case expected : List.of(
                new Case("402", List.of(poor), SparkRayErrorKind.INSUFFICIENT_BALANCE, false, ""),
                new Case("429", List.of(slowDown), SparkRayErrorKind.RATE_LIMIT, false, ""),
                new Case("403 page", List.of(new Answer(403, "<html>")), SparkRayErrorKind.PROTOCOL, false, ""),
                new Case("408", List.of(new Answer(408, error("timeout", "timed out"))), SparkRayErrorKind.OTHER, true, ""),
                new Case("503", List.of(down, down, down), SparkRayErrorKind.SERVER, true, ""),
                new Case("503 then 429", List.of(down, slowDown), SparkRayErrorKind.RATE_LIMIT, true, ""),
                new Case("503 then 402", List.of(down, poor), SparkRayErrorKind.INSUFFICIENT_BALANCE, true, ""),
                new Case("502 page then 402", List.of(new Answer(502, "<html>"), poor),
                        SparkRayErrorKind.INSUFFICIENT_BALANCE, true, ""),
                new Case("a drop then 402", List.of(DROPPED, poor), SparkRayErrorKind.INSUFFICIENT_BALANCE, true, ""),
                new Case("a drop then 429", List.of(DROPPED, slowDown), SparkRayErrorKind.RATE_LIMIT, true, ""),
                new Case("2xx page", List.of(new Answer(200, "<html>")), SparkRayErrorKind.PROTOCOL, true, ""),
                new Case("2xx without an ID", List.of(new Answer(202, "{}")), SparkRayErrorKind.PROTOCOL, true, ""),
                new Case("2xx page naming the task", List.of(new Answer(202, "<html>", Map.of("X-SparkRay-Task-Id", "sr_9"))),
                        SparkRayErrorKind.PROTOCOL, true, "sr_9"),
                new Case("2xx record that does not map, naming the task",
                        List.of(new Answer(202, "{\"taskId\":{}}", Map.of("X-SparkRay-Task-Id", "sr_9"))),
                        SparkRayErrorKind.PROTOCOL, true, "sr_9"),
                new Case("2xx record with an unreadable timestamp",
                        List.of(new Answer(202, "{\"taskId\":\"sr_1\",\"createdAt\":\"yesterday\"}")),
                        SparkRayErrorKind.PROTOCOL, true, ""),
                new Case("2xx record with an unreadable timestamp, naming the task",
                        List.of(new Answer(202, "{\"taskId\":\"sr_9\",\"createdAt\":\"yesterday\"}",
                                Map.of("X-SparkRay-Task-Id", "sr_9"))),
                        SparkRayErrorKind.PROTOCOL, true, "sr_9"))) {
            try (StubServer server = creating("/v1/tasks", expected.answers())) {
                SparkRayException failure = assertThrows(SparkRayException.class, () -> server.client()
                        .createTask(request().withExpectedCost(new BigDecimal("0.050")), null), expected.name());

                assertEquals(expected.kind(), failure.kind(), expected.name());
                assertEquals(expected.unknown(), failure.outcomeUnknown(), expected.name());
                assertEquals(expected.taskId(), failure.taskId(), expected.name());
                assertEquals(Optional.of(new BigDecimal("0.050")), failure.expectedCost(), expected.name());
                assertEquals(expected.answers().size(), server.recorded().size(), expected.name());
                server.recorded().forEach(sent ->
                        assertEquals(sent.header("Idempotency-Key"), failure.idempotencyKey(), expected.name()));
                String message = failure.getMessage();
                if (!expected.taskId().isEmpty()) {
                    assertTrue(message.contains("task sr_9 was created"), message);
                } else if (expected.unknown()) {
                    assertTrue(message.contains("idempotency key " + failure.idempotencyKey()), message);
                    assertTrue(message.contains("(expectedCost 0.050)"), message);
                } else {
                    assertFalse(message.contains("created"), message);
                }
            }
        }
    }

    @Test
    @DisplayName("a create that timed out is recovered under the reported key and amount: one task, not two")
    void timedOutRunIsRecoveredWithoutASecondTask() throws Exception {
        // One task per key and body, as the service keeps them.
        Map<String, String> tasks = new ConcurrentHashMap<>();
        AtomicInteger requests = new AtomicInteger();
        try (StubServer server = new StubServer().onData("/api/v1/jobs/quote", QUOTE)
                .on("/v1/tasks", (sent, exchange) -> {
                    String id = tasks.computeIfAbsent(sent.header("Idempotency-Key") + sent.body(),
                            key -> "sr_" + (tasks.size() + 1));
                    if (requests.incrementAndGet() == 1) {
                        pause(900);
                    }
                    StubServer.respond(exchange, 202, ACCEPTED.replace("sr_1", id));
                })) {
            SparkRayClient impatient = server.clientBuilder().requestTimeout(Duration.ofMillis(400)).build();
            SparkRayException failure = assertThrows(SparkRayTimeoutException.class,
                    () -> impatient.run(request(), CEILING));
            assertTrue(failure.outcomeUnknown());
            assertEquals("", failure.taskId());

            AcceptedTask original = server.client().createTask(
                    request().withExpectedCost(failure.expectedCost().orElseThrow()), failure.idempotencyKey());
            assertEquals("sr_1", original.taskId());
            assertEquals(1, tasks.size());
        }
    }

    @Test
    @DisplayName("a create interrupted while it waits for the answer may have gone through")
    void interruptedCreateIsUnknown() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (StubServer server = new StubServer().on("/v1/tasks", (sent, exchange) -> {
            arrived.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        })) {
            AtomicReference<SparkRayException> failure = new AtomicReference<>();
            AtomicReference<Boolean> flag = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                failure.set(assertThrows(SparkRayException.class, () -> server.client().createTask(request(), null)));
                flag.set(Thread.currentThread().isInterrupted());
            });
            worker.start();
            assertTrue(arrived.await(10, TimeUnit.SECONDS));
            worker.interrupt();
            worker.join(10_000);
            release.countDown();

            assertInstanceOf(SparkRayTransportException.class, failure.get());
            assertTrue(flag.get(), "the interrupt must stay visible to the caller");
            assertTrue(failure.get().outcomeUnknown());
            assertEquals(server.first("/v1/tasks").header("Idempotency-Key"), failure.get().idempotencyKey());
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    @DisplayName("advice never says to submit again, or that nothing was created, while the task may exist")
    void adviceFitsAnUnknownOutcome() throws Exception {
        Answer down = new Answer(503, error("task_creation_failed", "pricing is temporarily unavailable"));
        Answer poor = new Answer(402, error("insufficient_balance", "Your balance is too low for this request."));
        Answer dearer = new Answer(409, error("invalid_request", "review the updated price"));
        record Case(SparkRayErrorKind kind, List<Answer> unclear, List<Answer> clear) { }
        for (Case expected : List.of(
                new Case(SparkRayErrorKind.PRICING_UNAVAILABLE, List.of(down, down, down), null),
                new Case(SparkRayErrorKind.INSUFFICIENT_BALANCE, List.of(DROPPED, poor), List.of(poor)),
                new Case(SparkRayErrorKind.PRICE_CHANGED, List.of(DROPPED, dearer), List.of(dearer)))) {
            SparkRayApiException failure = refused(expected.unclear(), "k-1");
            assertEquals(expected.kind(), failure.kind());
            assertEquals("The task may have been created: send the identical request again with idempotency key k-1"
                    + " to get the original task back without paying twice.", failure.remediation());
            for (String text : List.of(failure.remediation(), failure.describe())) {
                for (String wrong : List.of("othing was created", "submit", "Retry later", "Add funds")) {
                    assertFalse(text.contains(wrong), text);
                }
            }
            assertTrue(failure.describe().endsWith(" -> " + failure.remediation()), failure.describe());
            assertEquals(failure.describe().indexOf("k-1"), failure.describe().lastIndexOf("k-1"),
                    failure.describe());

            if (expected.clear() != null) {
                String advice = refused(expected.clear(), "k-1").remediation();
                assertFalse(advice.contains("may have been created"), advice);
                assertTrue(advice.contains("submit"), advice);
            }
        }
        // With a task to read, that comes first and the cause still gets its advice.
        try (StubServer server = accepting(new Answer(403,
                error("forbidden", "operation not available to this API key")))) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().run(request(), CEILING));
            assertTrue(failure.remediation().startsWith("Task sr_1 was created and is billed normally"),
                    failure.remediation());
            assertTrue(failure.remediation().contains("This key lacks the permission"), failure.remediation());
        }
    }

    @Test
    @DisplayName("kind() reads the service's message, not the recovery advice added to it")
    void kindIgnoresTheAdvice() throws Exception {
        // The advice quotes the caller's key, so a key can contain any of the phrases kind() looks for.
        Answer slowDown = new Answer(429, error("rate_limit_exceeded", "slow down"), Map.of("Retry-After", "120"));
        SparkRayApiException failure = refused(List.of(DROPPED, slowDown), "too many active tasks");
        assertTrue(failure.getMessage().contains("too many active tasks"), failure.getMessage());
        assertEquals(SparkRayErrorKind.RATE_LIMIT, failure.kind());
    }

    private static SparkRayApiException refused(List<Answer> answers, String key) throws IOException {
        try (StubServer server = creating("/v1/tasks", answers)) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().createTask(request(), key));
            assertEquals(answers.size(), server.recorded().size());
            return failure;
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("the task ID is read from the response header when an accepted body lacks it")
    void taskIdFallsBackToTheHeader() throws Exception {
        try (StubServer server = creating("/v1/tasks",
                List.of(new Answer(202, "{\"state\":\"queued\"}", Map.of("X-SparkRay-Task-Id", "sr_9"))))) {
            AcceptedTask accepted = server.client().createTask(request(), null);
            assertEquals("sr_9", accepted.taskId());
            assertEquals(TaskState.QUEUED, accepted.state());
        }
    }

    @Test
    @DisplayName("a failed retryTask reports its key too")
    void failedRetryReportsItsKey() throws Exception {
        Answer down = new Answer(503, "{\"code\":503,\"msg\":\"temporarily unavailable\"}");
        try (StubServer server = creating("/api/v1/jobs/retry", List.of(down, down, down))) {
            SparkRayException failure = assertThrows(SparkRayException.class,
                    () -> server.client().retryTask("sr_0", null));
            assertEquals(server.last("/jobs/retry").header("Idempotency-Key"), failure.idempotencyKey());
            assertTrue(failure.outcomeUnknown());
            assertTrue(failure.expectedCost().isEmpty());
        }
        try (StubServer server = creating("/api/v1/jobs/retry",
                List.of(new Answer(200, "{\"code\":40201,\"msg\":\"refused\"}")))) {
            SparkRayException failure = assertThrows(SparkRayException.class,
                    () -> server.client().retryTask("sr_0", "k"));
            assertEquals(SparkRayErrorKind.INSUFFICIENT_BALANCE, failure.kind());
            assertFalse(failure.outcomeUnknown(), "the envelope's code says nothing was created");
        }
        try (StubServer server = creating("/api/v1/jobs/retry",
                List.of(new Answer(200, "{\"code\":200,\"msg\":\"success\"}", Map.of("X-SparkRay-Task-Id", "sr_9"))))) {
            SparkRayException failure = assertThrows(SparkRayProtocolException.class,
                    () -> server.client().retryTask("sr_0", "k"));
            assertTrue(failure.outcomeUnknown(), "a success without data still is a success");
            assertEquals("sr_9", failure.taskId());
        }
    }

    @Test
    @DisplayName("failures that are not about a create carry no key and no task")
    void otherFailuresCarryNothing() throws Exception {
        try (StubServer server = creating("/v1/tasks/sr_1", List.of(new Answer(404, error("not_found", "task not found"))))) {
            SparkRayException failure = assertThrows(SparkRayException.class, () -> server.client().getTask("sr_1"));
            assertEquals("", failure.taskId());
            assertEquals("", failure.idempotencyKey());
            assertFalse(failure.outcomeUnknown());
            assertEquals("task not found", failure.getMessage());
        }
    }

    @Test
    @DisplayName("creates get 40 seconds by default, other calls 30, and a configured requestTimeout wins")
    void createBudget() throws Exception {
        // A Retry-After that fits the budget is waited out, one that does not is returned at once:
        // 35 seconds tells a 40-second budget from a 30-second one without waiting for either.
        Answer wait = new Answer(503, "{\"code\":503,\"msg\":\"later\"}", Map.of("Retry-After", "35"));
        List<Answer> answers = List.of(wait, new Answer(202, ACCEPTED));
        List<Long> slept = new ArrayList<>();
        try (StubServer server = creating("/v1/tasks", answers)) {
            assertEquals("sr_1", unconfigured(server, slept).build().createTask(request(), null).taskId());
            assertEquals(List.of(35_000L), slept);
        }
        try (StubServer server = creating("/api/v1/jobs/quote", answers)) {
            assertThrows(SparkRayApiException.class, () -> unconfigured(server, slept).build().quote(request()));
            assertEquals(1, server.recorded().size());
        }
        try (StubServer server = creating("/v1/tasks", answers)) {
            SparkRayClient client = unconfigured(server, slept)
                    .requestTimeout(SparkRayClient.DEFAULT_REQUEST_TIMEOUT).build();
            assertThrows(SparkRayApiException.class, () -> client.createTask(request(), null));
            assertEquals(1, server.recorded().size());
        }
    }

    private static SparkRayClient.Builder unconfigured(StubServer server, List<Long> slept) {
        return server.clientBuilder().randomSupplier(() -> 0.0d).sleeper(slept::add);
    }

    // ── prompt rewrites ─────────────────────────────────────────────────

    private static final String REWRITES = "/api/v1/prompts/enhance";
    private static final EnhancePromptRequest REWRITE = new EnhancePromptRequest("rain", null, null, null);

    private static String envelopeError(int code, String reason) {
        return "{\"code\":" + code + ",\"msg\":\"refused\""
                + (reason == null ? "" : ",\"data\":{\"reason\":\"" + reason + "\"}") + "}";
    }

    @Test
    @DisplayName("a rewrite whose answer was lost is fetched under the reported key, and charged once")
    void lostRewriteIsFetchedUnderItsKey() throws Exception {
        // As the service does it: a key with a finished rewrite returns that one, and only a finished
        // rewrite is charged.
        Map<String, Boolean> charged = new ConcurrentHashMap<>();
        try (StubServer server = new StubServer().on(REWRITES, (sent, exchange) -> {
            boolean replayed = charged.putIfAbsent(sent.header("Idempotency-Key"), true) != null;
            if (!replayed) {
                exchange.close();
                return;
            }
            StubServer.respond(exchange, 200, StubServer.envelope("{\"prompt\":\"Autumn rain\",\"costUsd\":\"0.0001\","
                    + "\"settled\":true,\"taskId\":\"sr_1\",\"replayed\":true}"));
        })) {
            SparkRayException failure = assertThrows(SparkRayTransportException.class,
                    () -> server.client().enhancePrompt(REWRITE));
            assertTrue(failure.outcomeUnknown());

            EnhancedPrompt original = server.client().enhancePrompt(REWRITE, failure.idempotencyKey());
            assertEquals("Autumn rain", original.prompt());
            assertTrue(original.replayed());
            assertEquals(1, charged.size());
        }
    }

    @Test
    @DisplayName("every failed rewrite reports its key, and whether it may have been charged")
    void failedRewritesReportTheirKey() throws Exception {
        // No task header belongs to a rewrite; one that turns up must not be taken for a task to read.
        Map<String, String> stray = Map.of("X-SparkRay-Task-Id", "sr_x");
        record Case(String name, Answer answer, SparkRayErrorKind kind, boolean unknown) { }
        for (Case expected : List.of(
                new Case("balance", new Answer(402, envelopeError(40201, null)), SparkRayErrorKind.INSUFFICIENT_BALANCE, false),
                new Case("refused content", new Answer(400, envelopeError(400, "CONTENT_REJECTED")),
                        SparkRayErrorKind.INVALID_REQUEST, false),
                new Case("rate limit", new Answer(429, envelopeError(429, null)), SparkRayErrorKind.RATE_LIMIT, false),
                new Case("failed and refunded", new Answer(503, envelopeError(50302, "ENHANCEMENT_FAILED")),
                        SparkRayErrorKind.SERVER, false),
                new Case("never started", new Answer(503, envelopeError(503, "ENHANCEMENT_UNAVAILABLE")),
                        SparkRayErrorKind.SERVER, false),
                new Case("not settled", new Answer(503, envelopeError(503, null)), SparkRayErrorKind.SERVER, true),
                new Case("key in use", new Answer(409, envelopeError(409, "CONFLICT")), SparkRayErrorKind.CONFLICT, true),
                new Case("408", new Answer(408, envelopeError(408, null)), SparkRayErrorKind.OTHER, true),
                new Case("gateway page", new Answer(502, "<html>", stray), SparkRayErrorKind.PROTOCOL, true),
                new Case("2xx page", new Answer(200, "<html>", stray), SparkRayErrorKind.PROTOCOL, true),
                new Case("2xx without data", new Answer(200, "{\"code\":200}", stray), SparkRayErrorKind.PROTOCOL, true),
                new Case("2xx that does not map", new Answer(200, StubServer.envelope("{\"costUsd\":\"x\"}"), stray),
                        SparkRayErrorKind.PROTOCOL, true))) {
            try (StubServer server = creating(REWRITES, List.of(expected.answer()))) {
                SparkRayException failure = assertThrows(SparkRayException.class,
                        () -> server.client().enhancePrompt(REWRITE), expected.name());

                assertEquals(expected.kind(), failure.kind(), expected.name());
                assertEquals(expected.unknown(), failure.outcomeUnknown(), expected.name());
                assertEquals("", failure.taskId(), expected.name());
                assertEquals(1, server.recorded().size(), expected.name());
                assertEquals(server.first(REWRITES).header("Idempotency-Key"), failure.idempotencyKey(), expected.name());
                String message = failure.getMessage();
                assertFalse(message.contains("the task"), message);
                assertEquals(expected.unknown(), message.contains("the rewrite may have been charged")
                        && message.contains("idempotency key " + failure.idempotencyKey()), message);
                if (failure instanceof SparkRayApiException refusal) {
                    assertEquals(expected.unknown(), refusal.remediation().startsWith("The rewrite may have been charged"),
                            refusal.remediation());
                }
            }
        }
    }

    @Test
    @DisplayName("a rewrite gets 50 seconds by default, and a configured requestTimeout wins")
    void rewriteBudget() throws Exception {
        // The clock moves 45 seconds between setting the budget and sending, which only 50 survives.
        try (StubServer server = new StubServer().onData(REWRITES, "{\"prompt\":\"Autumn rain\"}")) {
            assertEquals("Autumn rain", server.clientBuilder().clock(new SteppingClock()).build()
                    .enhancePrompt(REWRITE).prompt());
            assertThrows(SparkRayTimeoutException.class, () -> server.clientBuilder().clock(new SteppingClock())
                    .requestTimeout(SparkRayClient.DEFAULT_REQUEST_TIMEOUT).build().enhancePrompt(REWRITE));
            assertEquals(1, server.recorded().size());
        }
    }

    private static final class SteppingClock extends Clock {
        private Instant now = Instant.parse("2027-01-02T00:00:00Z");

        @Override
        public Instant instant() {
            Instant current = now;
            now = now.plusSeconds(45);
            return current;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    // ── 402 and 403 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("402 and 403 are told apart by code, and never retried")
    void billingAndPermissionKinds() throws Exception {
        record Case(int status, String body, SparkRayErrorKind kind) { }
        for (Case expected : List.of(
                new Case(402, error("insufficient_balance", "Your balance is too low for this request."),
                        SparkRayErrorKind.INSUFFICIENT_BALANCE),
                new Case(402, error("task_creation_failed", "insufficient balance"), SparkRayErrorKind.INSUFFICIENT_BALANCE),
                new Case(402, error("spend_cap_exceeded", "insufficient balance under this cap"),
                        SparkRayErrorKind.SPEND_CAP_EXCEEDED),
                new Case(402, error("payment_required", "pay"), SparkRayErrorKind.BILLING),
                new Case(403, error("model_not_allowed", "not for this key"), SparkRayErrorKind.MODEL_NOT_ALLOWED),
                new Case(403, error("forbidden", "client IP not allowed for this API key"), SparkRayErrorKind.IP_NOT_ALLOWED),
                new Case(403, error("forbidden", "This model isn't available on this account."),
                        SparkRayErrorKind.MODEL_UNAVAILABLE),
                new Case(403, "{\"code\":40303,\"msg\":\"refused\"}", SparkRayErrorKind.MODEL_UNAVAILABLE),
                new Case(403, "{\"code\":40310,\"msg\":\"Please verify your email address before uploading files.\"}",
                        SparkRayErrorKind.EMAIL_NOT_VERIFIED),
                new Case(403, error("forbidden", "operation not available to this API key"), SparkRayErrorKind.PERMISSION))) {
            try (StubServer server = creating("/v1/tasks", List.of(new Answer(expected.status(), expected.body())))) {
                SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                        () -> server.client().createTask(request(), null), expected.body());
                assertEquals(expected.kind(), failure.kind(), expected.body());
                assertFalse(failure.transientFailure(), expected.body());
                assertEquals(1, server.recorded().size(), expected.body());
            }
        }
    }

    @Test
    @DisplayName("an unverified email is described as blocking uploads, imports and keys, not model runs")
    void emailRemediation() {
        String advice = new SparkRayApiException("refused", 403, 40310, "", null).remediation();
        assertTrue(advice.contains("uploads, file imports and creating API keys"), advice);
        assertFalse(advice.contains("cannot run models"), advice);
        String account = new SparkRayApiException("refused", 403, 40303, "", null).remediation();
        assertTrue(account.contains("not available on this account"), account);
    }
}
