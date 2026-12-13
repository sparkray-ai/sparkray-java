package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The three read-only endpoints: balance, usage and task history.
 *
 * <p>They do not move money, but they are <em>about</em> money, and the classic mistake with this
 * kind of endpoint is to read a failed response as if it were a number - an HTTP 200 envelope with
 * a business code that means rejection, and a perfectly plausible-looking balance sitting inside
 * {@code data}. Treated as a success, the caller reads a balance that came from nowhere instead of
 * an error.
 */
class AccountAndHistoryTest {

    private static final String BALANCE = """
            {"balance":"12.345600000","available":"12.345600000","held":"0.900000000","currency":"USD",
             "someFieldAddedNextYear":true}""";

    private static final String USAGE = """
            {"from":"2026-09-13","to":"2026-09-19","timeZone":"UTC","totalCalls":4,"totalSpend":"0.270000000",
             "pendingCalls":1,"heldUsd":"0.090000000",
             "days":[{"day":"2026-09-14","calls":2,"succeeded":1,"failed":1,"spend":"0.180000000"},
                     {"day":"2026-09-19","calls":2,"succeeded":1,"failed":0,"spend":"0.090000000"}],
             "models":[{"model":"publisher/model-2.0/text-to-image","calls":4,"succeeded":2,"failed":1,
                        "spend":"0.270000000","lastUsedAt":"2026-09-19T08:32:00Z"}],
             "origins":[{"origin":"api","calls":4,"succeeded":2,"failed":1,"spend":"0.270000000"}],
             "keys":[{"apiKeyId":"key_1","calls":4,"succeeded":2,"failed":1,"spend":"0.270000000"}]}""";

    private static final String PAGE_ONE = """
            {"object":"list","data":[
              {"taskId":"task_1","model":"publisher/model-2.0/text-to-image","state":"succeeded","cost":"0.09",
               "settled":true,"createdAt":"2026-09-19T08:30:00Z","deadlineAt":"2026-09-19T09:00:00Z",
               "completedAt":"2026-09-19T08:31:12Z"},
              {"taskId":"task_2","model":"publisher/model-2.0/text-to-image","state":"running","cost":"0.09",
               "settled":false,"createdAt":"2026-09-19T08:32:00Z","deadlineAt":"2026-09-19T09:02:00Z"}],
             "has_more":true,"next_cursor":"cur_page_two"}""";

    private static final String PAGE_TWO = """
            {"object":"list","data":[
              {"taskId":"task_3","model":"publisher/model-2.0/text-to-image","state":"failed","cost":"0",
               "settled":true,"createdAt":"2026-09-19T08:35:00Z","deadlineAt":"2026-09-19T09:05:00Z",
               "completedAt":"2026-09-19T08:35:40Z"}],
             "has_more":false,"next_cursor":""}""";

    @Test
    @DisplayName("the balance reads balance, available, held and currency as exact decimals")
    void balance() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/chat/credit", BALANCE)) {
            Balance balance = server.client().getBalance();

            assertEquals(new BigDecimal("12.345600000"), balance.balance());
            assertEquals(new BigDecimal("12.345600000"), balance.available());
            assertEquals(new BigDecimal("0.900000000"), balance.held());
            assertEquals("USD", balance.currency());
            assertEquals("/api/v1/chat/credit", server.first("/chat/credit").path());
            assertEquals("GET", server.first("/chat/credit").method());
        }
    }

    @Test
    @DisplayName("usage comes back as dates and exact decimals, with settled and pending apart, and sparse buckets")
    void usage() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/usage", USAGE)) {
            UsageReport report = server.client().getUsage(LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 19));

            assertEquals(LocalDate.of(2026, 9, 13), report.from());
            assertEquals(LocalDate.of(2026, 9, 19), report.to(), "the upper bound is inclusive");
            assertEquals("UTC", report.timeZone());
            assertEquals(4L, report.totalCalls());
            assertEquals(new BigDecimal("0.270000000"), report.totalSpend());
            assertEquals(1L, report.pendingCalls(), "unsettled tasks are counted apart from the spend");
            assertEquals(new BigDecimal("0.090000000"), report.heldUsd());

            assertEquals(2, report.days().size(),
                    "a seven-day range with two active days returns two buckets, not seven");
            assertEquals(LocalDate.of(2026, 9, 14), report.days().get(0).day());
            assertEquals(new BigDecimal("0.180000000"), report.days().get(0).spend());
            assertEquals(1L, report.days().get(0).failed());
            UsageByModel model = report.models().get(0);
            assertEquals("publisher/model-2.0/text-to-image", model.model());
            assertEquals(new BigDecimal("0.270000000"), model.spend());
            assertEquals(Instant.parse("2026-09-19T08:32:00Z"), model.lastUsedAt());
            assertEquals("api", report.origins().get(0).origin());
            assertEquals(4L, report.origins().get(0).calls());
            assertEquals("key_1", report.keys().get(0).apiKeyId());
            assertEquals(new BigDecimal("0.270000000"), report.keys().get(0).spend());

            assertEquals("/api/v1/usage?from=2026-09-13&to=2026-09-19", server.first("/usage").path());
        }
    }

    @Test
    @DisplayName("usage filters go on the query string; absent arrays read as empty lists")
    void usageFilters() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/usage", """
                {"from":"2026-09-13","to":"2026-09-19","timeZone":"UTC","totalCalls":0,"totalSpend":"0",
                 "pendingCalls":0,"heldUsd":"0"}""")) {
            SparkRayClient client = server.client();
            UsageReport report = client.getUsage(LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 19),
                    "publisher/model-2.0/text-to-image", TaskState.SUCCEEDED, "api");

            assertEquals("/api/v1/usage?from=2026-09-13&to=2026-09-19&model=publisher%2Fmodel-2.0%2Ftext-to-image"
                    + "&state=succeeded&origin=api", server.first("/usage").path());
            assertTrue(report.days().isEmpty());
            assertTrue(report.models().isEmpty());
            assertTrue(report.origins().isEmpty());
            assertTrue(report.keys().isEmpty());

            assertThrows(IllegalArgumentException.class,
                    () -> client.getUsage(null, null, null, TaskState.UNKNOWN, null));
            assertThrows(IllegalArgumentException.class, () -> client.getUsage(null, null, " ", null, null));
            assertThrows(IllegalArgumentException.class, () -> client.getUsage(null, null, null, null, ""));
            assertEquals(1, server.count("/usage"), "the refused filters never left the process");
        }
    }

    @Test
    @DisplayName("an unbounded usage query sends no query string, leaving the window to the service")
    void usageWithoutARange() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/usage", USAGE)) {
            SparkRayClient client = server.client();
            client.getUsage();

            assertEquals("/api/v1/usage", server.first("/usage").path());
            assertThrows(IllegalArgumentException.class,
                    () -> client.getUsage(LocalDate.of(2026, 9, 20), LocalDate.of(2026, 9, 13)),
                    "a reversed range is a local mistake; spending a round trip on it teaches nothing");
        }
    }

    @Test
    @DisplayName("task history maps metadata only, and an in-flight row has no completion time")
    void listTasks() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> StubServer.respond(exchange, 200, PAGE_ONE))) {
            TaskPage page = server.client().listTasks();

            assertEquals("/v1/tasks", server.first("/v1/tasks").path(), "an unset filter adds no query string");
            assertEquals(List.of("task_1", "task_2"), page.taskIds());
            assertTrue(page.hasMore());
            assertEquals("cur_page_two", page.nextCursor());

            TaskSummary done = page.items().get(0);
            assertEquals(TaskState.SUCCEEDED, done.state());
            assertTrue(done.terminal());
            assertTrue(done.settled());
            assertEquals(new BigDecimal("0.09"), done.cost());
            assertEquals(Instant.parse("2026-09-19T08:31:12Z"), done.completion().orElseThrow());

            TaskSummary running = page.items().get(1);
            assertFalse(running.terminal());
            assertFalse(running.settled(), "an unsettled cost is the hold, which is a ceiling and not a bill");
            assertTrue(running.completion().isEmpty());
        }
    }

    @Test
    @DisplayName("every filter is URL-encoded onto the query string, and UNKNOWN is refused locally")
    void taskFilterEncoding() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> StubServer.respond(exchange, 200, PAGE_TWO))) {
            server.client().listTasks(TaskFilter.all()
                    .withRange(LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 20))
                    .withState(TaskState.SUCCEEDED)
                    .withModel("publisher/model-2.0/text-to-image")
                    .withLimit(50));

            assertEquals("/v1/tasks?from=2026-09-13&to=2026-09-20&state=succeeded"
                            + "&model=publisher%2Fmodel-2.0%2Ftext-to-image&limit=50",
                    server.first("/v1/tasks").path());

            // UNKNOWN has an empty wire value. Letting it through would send state=, the server
            // would reject it as an empty parameter, and the resulting 400 would bear no visible
            // relation to anything the caller wrote.
            assertThrows(IllegalArgumentException.class, () -> TaskFilter.all().withState(TaskState.UNKNOWN));
            assertThrows(IllegalArgumentException.class, () -> TaskFilter.all().withLimit(0));
            assertThrows(IllegalArgumentException.class,
                    () -> TaskFilter.all().withRange(LocalDate.of(2026, 9, 20), LocalDate.of(2026, 9, 13)));
        }
    }

    @Test
    @DisplayName("an invalid task-list filter arrives in the envelope dialect and keeps its reason and request ID")
    void invalidTaskFilterIsAnEnvelope() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> {
            hits.incrementAndGet();
            StubServer.respond(exchange, 400, "{\"code\":400,\"msg\":\"invalid cursor\","
                    + "\"data\":{\"reason\":\"INVALID_FILTER\"},\"request_id\":\"req_filter\"}");
        })) {
            SparkRayApiException rejected = assertThrows(SparkRayApiException.class,
                    () -> server.client().listTasks(TaskFilter.all().withCursor("not-a-cursor")));

            assertEquals(400, rejected.httpStatus());
            assertEquals(400, rejected.businessCode());
            assertEquals(java.util.Optional.of("INVALID_FILTER"), rejected.reason());
            assertEquals("req_filter", rejected.requestId());
            assertEquals("invalid cursor", rejected.getMessage());
            assertEquals(SparkRayErrorKind.INVALID_REQUEST, rejected.kind());
            assertEquals(1, hits.get(), "a rejected filter is not retried");
        }
    }

    @Test
    @DisplayName("the page size ceiling is the service's to enforce, not a constant frozen into this client")
    void pageSizeUpperBoundIsNotCopiedLocally() throws Exception {
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) -> StubServer.respond(exchange, 200, PAGE_TWO))) {
            // The contract's upper bound today is 100, and it is deliberately not enforced
            // locally: copying a limit into the client buries a constant that will expire - the day
            // the server relaxes to 200, this would still reject 150 on its behalf, and silently.
            // The cost of not checking is one round trip and an ordinary 400, far cheaper than a
            // stale local ceiling.
            server.client().listTasks(TaskFilter.all().withLimit(500));

            assertEquals("/v1/tasks?limit=500", server.first("/v1/tasks").path(),
                    "an out-of-range page size must reach the service, which owns that number");
        }
    }

    @Test
    @DisplayName("paging moves the cursor and nothing else")
    void pagination() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (StubServer server = new StubServer().on("/v1/tasks", (request, exchange) ->
                StubServer.respond(exchange, 200, calls.incrementAndGet() == 1 ? PAGE_ONE : PAGE_TWO))) {
            SparkRayClient client = server.client();
            TaskFilter filter = TaskFilter.all()
                    .withRange(LocalDate.of(2026, 9, 13), LocalDate.of(2026, 9, 20))
                    .withLimit(2);

            TaskPage first = client.listTasks(filter);
            TaskPage second = client.listTasks(filter.withCursor(first.nextCursor()));

            assertEquals(2, calls.get());
            assertEquals(List.of("task_3"), second.taskIds());
            assertFalse(second.hasMore());
            assertNull(second.nextCursor(), "the last page carries no cursor");

            // Every filter other than the cursor must be repeated verbatim. The contract says to
            // keep filters stable while paging, and the reason is concrete: a cursor only means
            // anything to the query that issued it, so a changed filter asks two different
            // questions and staples the two answers together. Nothing reports that.
            assertEquals("/v1/tasks?from=2026-09-13&to=2026-09-20&limit=2", server.first("/v1/tasks").path());
            assertEquals("/v1/tasks?from=2026-09-13&to=2026-09-20&limit=2&cursor=cur_page_two",
                    server.last("/v1/tasks").path());
        }
    }

    @Test
    @DisplayName("a business code inside an HTTP 200 envelope is a failure, not a reading")
    void businessCodeIsNotSuccess() throws Exception {
        // Job-surface endpoints can answer with an HTTP 200 envelope whose business code means
        // rejection, and with a perfectly plausible-looking number sitting in data. Read as a
        // success, the caller receives a balance from nowhere, a usage report from nowhere, rather
        // than an error - the error disappears without a sound.
        String[][] endpoints = {
            {"/api/v1/chat/credit", "{\"balance\":\"999.00\",\"available\":\"999.00\",\"held\":\"0\","
                    + "\"currency\":\"USD\"}"},
            {"/api/v1/usage", "{\"from\":\"2026-09-13\",\"to\":\"2026-09-19\",\"timeZone\":\"UTC\","
                    + "\"totalCalls\":0,\"totalSpend\":\"0\",\"pendingCalls\":0,\"heldUsd\":\"0\","
                    + "\"days\":[],\"models\":[],\"origins\":[],\"keys\":[]}"},
            {"/api/v1/jobs/retry", "{\"taskId\":\"sr_2\",\"state\":\"queued\",\"estimatedCost\":\"1\"}"},
        };

        for (String[] endpoint : endpoints) {
            AtomicInteger hits = new AtomicInteger();
            try (StubServer server = new StubServer().on(endpoint[0], (request, exchange) -> {
                hits.incrementAndGet();
                StubServer.respond(exchange, 200, "{\"code\":40301,\"msg\":\"this key may not call that model\","
                        + "\"data\":" + endpoint[1] + ",\"request_id\":\"req_403\"}");
            })) {
                SparkRayClient client = server.client();
                SparkRayApiException failure = assertThrows(SparkRayApiException.class, () -> {
                    switch (endpoint[0]) {
                        case "/api/v1/chat/credit" -> client.getBalance();
                        case "/api/v1/usage" -> client.getUsage();
                        default -> client.retryTask("sr_1", null);
                    }
                });

                assertEquals(40301, failure.businessCode(), endpoint[0] + " swallowed the business code");
                assertEquals(200, failure.httpStatus(), "the transport said fine; the platform did not");
                assertEquals("req_403", failure.requestId());
                assertFalse(failure.transientFailure());
                assertEquals(1, hits.get(), "a refusal this definite must not be resent");
            }
        }
    }
}
