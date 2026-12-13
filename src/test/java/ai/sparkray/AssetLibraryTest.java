package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The asset library: what goes on the wire for every method and parameter, and
 * the negative case next to each one - the value that must not be sent, the request that must not
 * leave the process, the failure that must not be retried.
 */
class AssetLibraryTest {

    private static final ObjectMapper MAPPER = SparkRayClient.newObjectMapper();
    private static final Pattern UUID =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private static String asset(String id) {
        return asset(id, "Hero portrait", false);
    }

    // The contract's Asset: id, uri, url, name, kind, contentType, bytes, source, sourceId, favorite,
    // tags, model and createdAt are required; the signed URL arrives as url / urlExpiresAt.
    private static String asset(String id, String name, boolean favorite) {
        return """
                {"id":"%1$s","uri":"sparkray://a/%1$s","url":"https://preview.example.test/private",
                 "urlExpiresAt":"2026-10-11T08:40:11Z","name":"%2$s","kind":"image","contentType":"image/png",
                 "bytes":1843201,"width":1536,"height":1024,"source":"task_output","sourceId":"sr_1",
                 "favorite":%3$s,"tags":["hero","final"],"model":"publisher/model-5.0/text-to-image",
                 "workspaceId":"ws_1","canRename":true,"canDelete":true,"createdAt":"2026-10-11T08:20:11Z"}"""
                .formatted(id, name, favorite);
    }

    // The contract's AssetList: every match in one response, nextCursor always null.
    private static String page(String... ids) {
        List<String> items = new ArrayList<>();
        for (String id : ids) {
            items.add(asset(id));
        }
        return "{\"items\":[" + String.join(",", items) + "],"
                + "\"usage\":{\"count\":" + ids.length + ",\"bytes\":" + (1843201L * ids.length) + "},"
                + "\"limits\":{\"maxCount\":1000,\"maxBytes\":1073741824,\"maxFileBytes\":104857600,"
                + "\"nameMaxChars\":120},\"nextCursor\":null}";
    }

    private static String failure(int status, String extra) {
        return "{\"code\":" + status + ",\"msg\":\"refused by the asset library\",\"request_id\":\"req_fail\""
                + (extra == null ? "" : "," + extra) + "}";
    }

    /** One scripted reply. */
    private record Reply(int status, String body, Map<String, String> headers) {
        static Reply ok(String data) {
            return new Reply(200, StubServer.envelope(data), Map.of());
        }

        static Reply fail(int status, String extra) {
            return new Reply(status, failure(status, extra), Map.of());
        }
    }

    /** Answers the asset routes from a queue, one reply per request, and fails loudly when it runs dry. */
    private static StubServer scripted(Reply... replies) throws IOException {
        Deque<Reply> queue = new ArrayDeque<>(List.of(replies));
        StubServer server = new StubServer();
        server.on("/api/v1/assets", (request, exchange) -> answer(queue, exchange));
        return server;
    }

    private static void answer(Deque<Reply> queue, HttpExchange exchange) throws IOException {
        Reply reply = queue.poll();
        if (reply == null) {
            StubServer.respond(exchange, 500, "{\"code\":500,\"msg\":\"unexpected request\",\"request_id\":\"x\"}");
            return;
        }
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        StubServer.respond(exchange, reply.status(), reply.body());
    }

    private static SparkRayClient client(StubServer server, int maxRetries) {
        return server.clientBuilder().maxRetries(maxRetries).build();
    }

    private static Map<String, String> query(StubServer.Recorded request) {
        Map<String, String> values = new java.util.LinkedHashMap<>();
        String path = request.path();
        int at = path.indexOf('?');
        if (at < 0) {
            return values;
        }
        for (String pair : path.substring(at + 1).split("&")) {
            int eq = pair.indexOf('=');
            values.put(pair.substring(0, eq),
                    java.net.URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8));
        }
        return values;
    }

    // Every name=value pair in order, decoded, so repeated parameters (model, tag) stay visible.
    private static List<String> queryPairs(StubServer.Recorded request) {
        List<String> pairs = new ArrayList<>();
        String path = request.path();
        int at = path.indexOf('?');
        if (at < 0) {
            return pairs;
        }
        for (String pair : path.substring(at + 1).split("&")) {
            pairs.add(java.net.URLDecoder.decode(pair, java.nio.charset.StandardCharsets.UTF_8));
        }
        return pairs;
    }

    private static String pathOnly(StubServer.Recorded request) {
        int at = request.path().indexOf('?');
        return at < 0 ? request.path() : request.path().substring(0, at);
    }

    // ── create ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("create posts the source and generates a fresh Idempotency-Key on every call")
    void createGeneratesAKey() throws Exception {
        try (StubServer server = scripted(Reply.ok(asset("ast_hero")), Reply.ok(asset("ast_hero")))) {
            SparkRayAssets assets = server.client().assets();

            Asset saved = assets.create(CreateAssetRequest.fromTaskOutput("sr_1"));
            assets.create(CreateAssetRequest.fromTaskOutput("sr_1"));

            assertEquals("sparkray://a/ast_hero", saved.uri());
            assertEquals(AssetKind.IMAGE, saved.kind());
            assertEquals(AssetSource.TASK_OUTPUT, saved.source());
            assertEquals(List.of("hero", "final"), saved.tags());
            assertFalse(saved.existing(), "existing is only sent when the source was already saved");
            StubServer.Recorded first = server.recorded().get(0);
            assertEquals("POST", first.method());
            assertEquals("/api/v1/assets", first.path());
            JsonNode body = MAPPER.readTree(first.body());
            assertEquals("task_output", body.get("source").asText());
            assertEquals("sr_1", body.get("taskId").asText());
            assertEquals(2, body.size(), "the contract refuses unknown body fields, so only source and taskId go out");
            assertFalse(body.has("key"), "unset fields are absent, not null");
            assertFalse(body.has("name"));

            String one = first.header("Idempotency-Key");
            String two = server.recorded().get(1).header("Idempotency-Key");
            assertTrue(UUID.matcher(one).matches(), one);
            assertTrue(UUID.matcher(two).matches(), two);
            assertNotEquals(one, two, "a constant key would replay the first save instead of making a second");
        }
    }

    @Test
    @DisplayName("a caller's Idempotency-Key is sent unchanged, and a blank or oversized one never leaves")
    void createWithACallerKey() throws Exception {
        try (StubServer server = scripted(Reply.ok(asset("ast_still")))) {
            SparkRayAssets assets = server.client().assets();

            assets.create(CreateAssetRequest.fromTaskOutput("sr_1", "out-1").withName("Still"), "save-still-1");
            assertEquals("save-still-1", server.first("/assets").header("Idempotency-Key"));
            JsonNode body = MAPPER.readTree(server.first("/assets").body());
            assertEquals("task_output", body.get("source").asText());
            assertEquals("sr_1", body.get("taskId").asText());
            assertEquals("out-1", body.get("key").asText());
            assertEquals("Still", body.get("name").asText());

            CreateAssetRequest upload = CreateAssetRequest.fromUpload("fil_1");
            assertThrows(IllegalArgumentException.class, () -> assets.create(upload, "   "),
                    "a blank key is a mistake to report, not one to paper over with a generated key");
            assertThrows(IllegalArgumentException.class, () -> assets.create(upload, "k".repeat(256)),
                    "Idempotency-Key is at most 255 characters");
            assertThrows(IllegalArgumentException.class, () -> assets.create(upload, "a\r\nb"));
            assertEquals(1, server.count("/assets"), "none of the refused keys reached the service");
        }
    }

    @Test
    @DisplayName("a transport retry of create replays the same Idempotency-Key")
    void createRetryKeepsTheKey() throws Exception {
        try (StubServer server = scripted(Reply.fail(503, null), Reply.ok(asset("ast_up")))) {
            server.client().assets().create(CreateAssetRequest.fromUpload("sparkray://f/fil_1"));

            List<StubServer.Recorded> calls = server.recorded();
            assertEquals(2, calls.size());
            assertTrue(UUID.matcher(calls.get(0).header("Idempotency-Key")).matches());
            assertEquals(calls.get(0).header("Idempotency-Key"), calls.get(1).header("Idempotency-Key"),
                    "a retry under a new key could save the same file twice");
            assertEquals("sparkray://f/fil_1", MAPPER.readTree(calls.get(1).body()).get("fileId").asText());
        }
    }

    @Test
    @DisplayName("each factory fills only its own source's fields, and an incomplete source is refused locally")
    void createRequestShapes() throws Exception {
        assertEquals("{\"source\":\"task_output\",\"taskId\":\"sr_1\",\"key\":\"out-0\"}",
                MAPPER.writeValueAsString(CreateAssetRequest.fromTaskOutput(" sr_1 ", "out-0")));
        assertEquals("{\"source\":\"task_output\",\"taskId\":\"sr_1\"}",
                MAPPER.writeValueAsString(CreateAssetRequest.fromTaskOutput("sr_1")));
        assertEquals("{\"source\":\"upload\",\"fileId\":\"fil_1\",\"name\":\"Voice\"}",
                MAPPER.writeValueAsString(CreateAssetRequest.fromUpload("fil_1").withName("Voice")));

        assertThrows(IllegalArgumentException.class, () -> CreateAssetRequest.fromTaskOutput(" "));
        assertThrows(IllegalArgumentException.class, () -> CreateAssetRequest.fromTaskOutput("sr_1", "  "));
        assertThrows(IllegalArgumentException.class, () -> CreateAssetRequest.fromUpload(""));
        assertThrows(IllegalArgumentException.class,
                () -> new CreateAssetRequest(AssetSource.UPLOAD, "sr_1", null, null, null),
                "an upload save without a fileId cannot be what the caller meant");
        assertThrows(IllegalArgumentException.class,
                () -> new CreateAssetRequest(AssetSource.UNKNOWN, null, null, "fil_1", null));
    }

    // ── list and listAll ────────────────────────────────────────────────

    @Test
    @DisplayName("list encodes every filter, repeats model and tag, and sends nothing when unset")
    void listEncodesEveryFilter() throws Exception {
        try (StubServer server = scripted(Reply.ok(page("ast_hero")), Reply.ok(page()))) {
            SparkRayAssets assets = server.client().assets();

            AssetPage first = assets.list(AssetFilter.all()
                    .withKind(AssetKind.IMAGE)
                    .withSource(AssetSource.TASK_OUTPUT)
                    .withSearch("hero portrait")
                    .withFavorite(true)
                    .withModels("publisher/model-5.0/text-to-image", " publisher/model-6.0/text-to-image ")
                    .withTags("hero", "final")
                    .withSort(AssetSort.NAME));
            AssetPage empty = assets.list();

            assertFalse(first.hasMore(), "the listing is not paginated");
            assertNull(first.nextCursor());
            assertEquals("ast_hero", first.items().get(0).id());
            assertEquals("https://preview.example.test/private", first.items().get(0).preview().orElseThrow());
            assertTrue(empty.items().isEmpty());

            StubServer.Recorded sent = server.recorded().get(0);
            assertEquals("GET", sent.method());
            assertEquals("/api/v1/assets", pathOnly(sent));
            assertEquals(List.of("kind=image", "source=task_output", "q=hero portrait", "favorite=true",
                    "model=publisher/model-5.0/text-to-image", "model=publisher/model-6.0/text-to-image",
                    "tag=hero", "tag=final", "sort=name"), queryPairs(sent),
                    "model and tag are repeated, one value each, and values are trimmed before they are sent");
            assertEquals("/api/v1/assets", server.recorded().get(1).path(), "no filters means no query string");
        }
    }

    @Test
    @DisplayName("favorite=false is a filter of its own and is sent; null and empty filters are left out")
    void favoriteFalseIsSent() throws Exception {
        try (StubServer server = scripted(Reply.ok(page()), Reply.ok(page()), Reply.ok(page()))) {
            SparkRayAssets assets = server.client().assets();

            assets.list(AssetFilter.all().withFavorite(false).withSort(AssetSort.SIZE));
            assets.list(AssetFilter.all().withFavorite(true).withFavorite(null));
            assets.list(AssetFilter.all().withSource(AssetSource.UPLOAD).withSource(null).withModels().withTags());

            Map<String, String> notFavorites = query(server.recorded().get(0));
            assertEquals("false", notFavorites.get("favorite"),
                    "dropping false would turn 'only the non-favorites' into 'everything'");
            assertEquals("size", notFavorites.get("sort"));
            assertFalse(notFavorites.containsKey("cursor"), "the listing has no cursor");
            assertFalse(notFavorites.containsKey("limit"), "the listing has no page size");
            assertEquals("/api/v1/assets", server.recorded().get(1).path(), "a cleared favorite is not sent");
            assertEquals("/api/v1/assets", server.recorded().get(2).path(),
                    "a cleared source and empty model and tag lists are not sent");
        }
    }

    @Test
    @DisplayName("blank filter values and UNKNOWN never leave the process, and a 404 is thrown as-is")
    void invalidFiltersAreRefusedLocally() throws Exception {
        try (StubServer server = scripted(Reply.fail(404, null))) {
            SparkRayClient client = client(server, 2);

            assertThrows(IllegalArgumentException.class, () -> AssetFilter.all().withModels("  "));
            assertThrows(IllegalArgumentException.class, () -> AssetFilter.all().withModels("a", null));
            assertThrows(IllegalArgumentException.class, () -> AssetFilter.all().withTags("tag\nx"));
            assertThrows(IllegalArgumentException.class, () -> AssetFilter.all().withKind(AssetKind.UNKNOWN));
            assertThrows(IllegalArgumentException.class, () -> AssetFilter.all().withSource(AssetSource.UNKNOWN));
            assertEquals(0, server.recorded().size(), "every refusal above happened before any request");

            SparkRayApiException missing = assertThrows(SparkRayApiException.class,
                    () -> client.assets().list(AssetFilter.all().withSource(AssetSource.UPLOAD)));
            assertEquals(404, missing.httpStatus());
            assertEquals(404, missing.businessCode());
            assertEquals("req_fail", missing.requestId());
            assertEquals(1, server.count("/assets"), "a 404 is an answer, not turbulence, and is not retried");
        }
    }

    @Test
    @DisplayName("an unknown sort is refused locally, and a known one resolves whatever its case")
    void sortIsValidatedLocally() throws Exception {
        try (StubServer server = scripted(Reply.ok(page()))) {
            SparkRayAssets assets = server.client().assets();

            assertThrows(IllegalArgumentException.class,
                    () -> assets.list(AssetFilter.all().withSort(AssetSort.fromWireValue("newest"))));
            assertThrows(IllegalArgumentException.class, () -> AssetSort.fromWireValue(" "));
            assertThrows(IllegalArgumentException.class, () -> AssetSort.fromWireValue(null));
            assertEquals(0, server.recorded().size(), "a typo in the sort costs no round trip");

            assets.list(AssetFilter.all().withSort(AssetSort.fromWireValue(" Oldest ")));
            assertEquals("oldest", query(server.first("/assets")).get("sort"));
        }
    }

    @Test
    @DisplayName("listAll makes one request with the filter and returns every match")
    void listAllIsOneRequest() throws Exception {
        try (StubServer server = scripted(Reply.ok(page("ast_1", "ast_2", "ast_3")))) {
            AssetFilter filter = AssetFilter.all()
                    .withKind(AssetKind.VIDEO).withFavorite(true).withSort(AssetSort.NAME);

            List<String> ids = new ArrayList<>();
            for (Asset item : server.client().assets().listAll(filter)) {
                ids.add(item.id());
            }

            assertEquals(List.of("ast_1", "ast_2", "ast_3"), ids);
            assertEquals(1, server.recorded().size(), "the listing is not paginated, so there is nothing to follow");
            assertEquals(List.of("kind=video", "favorite=true", "sort=name"), queryPairs(server.first("/assets")),
                    "no cursor and no limit: the contract defines neither for this route");
        }
    }

    @Test
    @DisplayName("a rejected filter is a 400 INVALID_FILTER thrown as-is and never retried")
    void invalidFilterIsNotRetried() throws Exception {
        try (StubServer server = scripted(Reply.fail(400, "\"data\":{\"reason\":\"INVALID_FILTER\"}"))) {
            SparkRayClient client = client(server, 3);

            SparkRayApiException rejected = assertThrows(SparkRayApiException.class,
                    () -> client.assets().list(AssetFilter.all().withTags("x".repeat(49))));

            assertEquals(400, rejected.httpStatus());
            assertEquals(400, rejected.businessCode());
            assertEquals(Optional.of("INVALID_FILTER"), rejected.reason());
            assertEquals(SparkRayErrorKind.INVALID_REQUEST, rejected.kind());
            assertEquals("req_fail", rejected.requestId());
            assertFalse(rejected.transientFailure());
            assertEquals(1, server.recorded().size(), "resending a rejected filter cannot succeed");
        }
    }

    // ── get, update, delete ─────────────────────────────────────────────

    @Test
    @DisplayName("get, update and delete address one asset by its bare id or by its sparkray://a/ reference")
    void addressingOneAsset() throws Exception {
        try (StubServer server = scripted(
                Reply.ok(asset("ast_hero")),
                Reply.ok(asset("ast_hero", "Hero v2", false)),
                Reply.ok("{\"id\":\"ast_hero\",\"deleted\":true}"))) {
            SparkRayAssets assets = server.client().assets();

            Asset one = assets.get("ast_hero");
            Asset renamed = assets.update("sparkray://a/ast_hero", "Hero v2", null);
            AssetDeleted deleted = assets.delete("  ast_hero  ");

            assertEquals("https://preview.example.test/private", one.preview().orElseThrow());
            assertEquals("publisher/model-5.0/text-to-image", one.generatedBy().orElseThrow());
            assertEquals("Hero v2", renamed.name());
            assertEquals("ast_hero", deleted.id());
            assertTrue(deleted.deleted());
            List<String> calls = server.recorded().stream().map(r -> r.method() + " " + r.path()).toList();
            assertEquals(List.of("GET /api/v1/assets/ast_hero", "PATCH /api/v1/assets/ast_hero",
                    "DELETE /api/v1/assets/ast_hero"), calls);
            assertEquals("{\"name\":\"Hero v2\"}", server.recorded().get(1).body());
            assertFalse(server.recorded().get(1).hasHeader("Idempotency-Key"),
                    "rename is safe to repeat and carries no key");
            assertFalse(server.recorded().get(2).hasHeader("Idempotency-Key"),
                    "delete is safe to repeat and carries no key");
        }
    }

    @Test
    @DisplayName("update sends only the fields given, and refuses a call that gives neither")
    void updateSendsOnlyWhatIsGiven() throws Exception {
        try (StubServer server = scripted(
                Reply.ok(asset("ast_hero", "Hero portrait", true)),
                Reply.ok(asset("ast_hero", "Hero v3", false)))) {
            SparkRayAssets assets = server.client().assets();

            Asset starred = assets.update("sparkray://a/ast_hero", null, true);
            assets.update("ast_hero", "Hero v3", false);

            assertTrue(starred.favorite());
            JsonNode toggle = MAPPER.readTree(server.recorded().get(0).body());
            assertTrue(toggle.get("favorite").asBoolean());
            assertFalse(toggle.has("name"), "a favorite-only update must leave the name alone");
            assertEquals("{\"name\":\"Hero v3\",\"favorite\":false}", server.recorded().get(1).body(),
                    "false is a value to send, not an absence");

            IllegalArgumentException neither =
                    assertThrows(IllegalArgumentException.class, () -> assets.update("ast_hero", null, null));
            assertTrue(neither.getMessage().contains("name, a favorite flag, or both"), neither.getMessage());
            assertEquals(2, server.recorded().size(), "the empty update never left the process");
        }
    }

    @Test
    @DisplayName("asset ids are path-encoded, and an empty id or reference is refused before any request")
    void assetIdsAreEncodedAndValidated() throws Exception {
        try (StubServer server = scripted(Reply.ok(asset("ast_hero")))) {
            SparkRayAssets assets = server.client().assets();

            assets.get("ast_a/../b");
            assertEquals("/api/v1/assets/ast_a%2F..%2Fb", server.first("/assets").path(),
                    "a slash in an id must not become a different path");

            assertThrows(IllegalArgumentException.class, () -> assets.get("sparkray://a/"));
            assertThrows(IllegalArgumentException.class, () -> assets.get(null));
            assertThrows(IllegalArgumentException.class, () -> assets.delete(" "));
            assertThrows(IllegalArgumentException.class, () -> assets.update("", "name", null));
            assertThrows(IllegalArgumentException.class, () -> assets.get("ast_a\r\nX-Injected: 1"));
            assertEquals(1, server.recorded().size(), "a blank id would have addressed the whole collection");
        }
    }

    @Test
    @DisplayName("an unknown asset is a 404 thrown as-is and not retried")
    void unknownAssetIsA404() throws Exception {
        try (StubServer server = scripted(Reply.fail(404, null))) {
            SparkRayApiException missing =
                    assertThrows(SparkRayApiException.class, () -> client(server, 3).assets().get("ast_gone"));

            assertEquals(404, missing.httpStatus());
            assertTrue(missing.reason().isEmpty());
            assertEquals(1, server.recorded().size());
        }
    }

    @Test
    @DisplayName("a kind or source added after this release parses as UNKNOWN, and new fields are ignored")
    void unknownValuesParse() throws Exception {
        Asset future = MAPPER.readValue("""
                {"id":"ast_doc","uri":"sparkray://a/ast_doc","url":"","name":"Brief","kind":"document",
                 "contentType":"application/pdf","bytes":10,"source":"import","sourceId":"x",
                 "favorite":false,"tags":[],"model":"","createdAt":"2026-10-12T08:00:00Z",
                 "existing":true,"someFieldAddedNextYear":true}""", Asset.class);

        assertEquals(AssetKind.UNKNOWN, future.kind());
        assertEquals(AssetSource.UNKNOWN, future.source());
        assertTrue(future.preview().isEmpty(), "an empty url means signing failed, not a link");
        assertTrue(future.generatedBy().isEmpty(), "an empty model means the asset was not generated");
        assertTrue(future.tags().isEmpty());
        assertTrue(future.existing());

        Asset noTags = MAPPER.readValue("{\"id\":\"ast_x\",\"uri\":\"sparkray://a/ast_x\"}", Asset.class);
        assertTrue(noTags.tags().isEmpty(), "an absent tag list reads as empty, not null");
    }

    // ── reasons ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("data.reason becomes SparkRayApiException.reason(), unknown values included and non-strings dropped")
    void reasonsArePassedThrough() throws Exception {
        try (StubServer server = scripted(
                Reply.fail(409, "\"data\":{\"reason\":\"LIBRARY_FULL\"}"),
                Reply.fail(400, "\"data\":{\"reason\":\"asset_reason_from_the_future\"}"),
                Reply.fail(400, null),
                Reply.fail(400, "\"data\":{\"reason\":42}"),
                Reply.fail(400, "\"data\":{\"reason\":\"\"}"))) {
            SparkRayAssets assets = client(server, 0).assets();
            List<SparkRayApiException> failures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                failures.add(assertThrows(SparkRayApiException.class,
                        () -> assets.create(CreateAssetRequest.fromUpload("fil_1"))));
            }

            assertEquals(Optional.of("LIBRARY_FULL"), failures.get(0).reason());
            assertEquals(409, failures.get(0).httpStatus());
            assertTrue(failures.get(0).remediation().contains("asset library is full"), failures.get(0).remediation());
            assertTrue(failures.get(0).describe().contains("reason=LIBRARY_FULL"), failures.get(0).describe());

            assertEquals(Optional.of("asset_reason_from_the_future"), failures.get(1).reason(),
                    "a reason the service adds later still reaches the caller, verbatim");
            assertTrue(failures.get(2).reason().isEmpty());
            assertFalse(failures.get(2).describe().contains("reason="));
            assertTrue(failures.get(3).reason().isEmpty(), "a reason that is not a string is no reason");
            assertTrue(failures.get(4).reason().isEmpty(), "an empty reason is no reason");
            for (SparkRayApiException failure : failures.subList(1, failures.size())) {
                assertEquals(400, failure.httpStatus());
                assertEquals(400, failure.businessCode());
            }
            for (SparkRayApiException failure : failures) {
                assertEquals("req_fail", failure.requestId());
            }
        }
    }

    @Test
    @DisplayName("a key without the read_assets permission gets a 403, thrown as-is and not retried")
    void forbiddenLibrary() throws Exception {
        try (StubServer server = scripted(Reply.fail(403, null))) {
            SparkRayApiException forbidden =
                    assertThrows(SparkRayApiException.class, () -> client(server, 2).assets().list());

            assertEquals(403, forbidden.httpStatus());
            assertTrue(forbidden.reason().isEmpty());
            assertEquals("refused by the asset library", forbidden.getMessage());
            assertEquals(1, server.recorded().size(), "a 403 is a decision, not a transient failure");
        }
    }

    @Test
    @DisplayName("a 429 whose Retry-After outlasts the budget surfaces at once, not after a futile wait")
    void dailyLimitFailsFast() throws Exception {
        Reply limited = new Reply(429, failure(429, null),
                Map.of("Retry-After", "3600"));
        try (StubServer server = scripted(limited, limited, limited, limited)) {
            SparkRayClient client = client(server, 3);
            long started = System.nanoTime();

            SparkRayApiException daily = assertThrows(SparkRayApiException.class,
                    () -> client.assets().create(CreateAssetRequest.fromUpload("fil_1")));

            Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertEquals(Optional.of(Duration.ofHours(1)), daily.retryAfter());
            assertEquals(1, server.recorded().size(),
                    "a wait that outlasts the whole request budget cannot lead to another attempt");
            assertTrue(elapsed.compareTo(Duration.ofSeconds(10)) < 0,
                    "the failure must not arrive only after sleeping to the deadline: " + elapsed);
        }
    }

    @Test
    @DisplayName("a 429 with a short Retry-After is still retried as before")
    void shortRetryAfterIsStillRetried() throws Exception {
        Reply limited = new Reply(429, failure(429, null), Map.of("Retry-After", "0"));
        try (StubServer server = scripted(limited, Reply.ok(page(null)))) {
            server.client().assets().list();

            assertEquals(2, server.recorded().size());
        }
    }

    // ── upload and save ─────────────────────────────────────────────────

    private static StubServer uploadAndSave(Reply save) throws IOException {
        StubServer server = new StubServer();
        server.on("/api/v1/common/upload-url", (request, exchange) -> StubServer.respond(exchange, 200,
                StubServer.envelope("""
                        {"fileId":"fil_9","key":"sparkray://f/fil_9",
                         "uploadUrl":"http://127.0.0.1:%d/storage/put?sig=abc","method":"PUT",
                         "headers":{"Content-Type":"image/png"},
                         "expiresAt":"2026-10-12T00:10:00Z","maxBytes":10485760}""".formatted(server.port()))));
        server.on("/storage/put", (request, exchange) -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.onData("/api/v1/files/", """
                {"fileId":"fil_9","status":"ready","bytes":4,"contentType":"image/png",
                 "sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                 "uri":"sparkray://f/fil_9","expiresAt":"2026-10-13T00:00:00Z"}""");
        Deque<Reply> queue = new ArrayDeque<>(List.of(save));
        server.on("/api/v1/assets", (request, exchange) -> answer(queue, exchange));
        return server;
    }

    @Test
    @DisplayName("uploadFile uploads, commits and saves under the file name")
    void uploadFileSavesUnderTheFileName(@TempDir Path directory) throws Exception {
        Path file = Files.write(directory.resolve("hero portrait.png"), new byte[] {(byte) 137, 80, 78, 71});
        try (StubServer server = uploadAndSave(Reply.ok(asset("ast_up")))) {
            Asset saved = server.client().assets().uploadFile(file);

            assertEquals("ast_up", saved.id());
            assertFalse(server.first("/storage/put").hasHeader("Authorization"),
                    "the storage hop never carries the key");
            StubServer.Recorded save = server.first("/api/v1/assets");
            assertEquals("POST", save.method());
            JsonNode body = MAPPER.readTree(save.body());
            assertEquals("upload", body.get("source").asText());
            assertEquals("fil_9", body.get("fileId").asText());
            assertEquals("hero portrait.png", body.get("name").asText());
            assertTrue(UUID.matcher(save.header("Idempotency-Key")).matches());
        }
    }

    @Test
    @DisplayName("uploadFile takes an explicit name, cuts a long default on code points, and saves nothing when the upload fails")
    void uploadFileNamesAndFailures(@TempDir Path directory) throws Exception {
        Path clip = Files.write(directory.resolve("clip.png"), new byte[] {1, 2, 3, 4});
        try (StubServer server = uploadAndSave(Reply.ok(asset("ast_clip")))) {
            server.client().assets().uploadFile(clip, "Opening shot");

            assertEquals("Opening shot", MAPPER.readTree(server.first("/api/v1/assets").body()).get("name").asText());
        }

        // 119 letters, then an emoji that takes two chars, then more: the default name is cut to
        // the contract's 120 code points, so it ends on the whole emoji rather than on half of it.
        String emoji = "\uD83D\uDE00";
        Path longName = Files.write(directory.resolve("a".repeat(119) + emoji + "tail.png"), new byte[] {1, 2, 3, 4});
        try (StubServer server = uploadAndSave(Reply.ok(asset("ast_long")))) {
            server.client().assets().uploadFile(longName);

            String name = MAPPER.readTree(server.first("/api/v1/assets").body()).get("name").asText();
            assertEquals("a".repeat(119) + emoji, name);
            assertEquals(120, name.codePointCount(0, name.length()));
        }

        try (StubServer server = new StubServer()) {
            server.on("/api/v1/common/upload-url", (request, exchange) -> StubServer.respond(exchange, 200,
                    StubServer.envelope("""
                            {"fileId":"fil_6","key":"sparkray://f/fil_6",
                             "uploadUrl":"http://127.0.0.1:%d/storage/put","method":"PUT","headers":{},
                             "expiresAt":"2026-10-12T00:10:00Z","maxBytes":10485760}""".formatted(server.port()))));
            server.on("/storage/put", (request, exchange) -> {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
            });
            server.on("/api/v1/assets", (request, exchange) -> StubServer.respond(exchange, 200,
                    StubServer.envelope(asset("ast_never"))));

            assertThrows(SparkRayUploadException.class, () -> server.client().assets().uploadFile(clip));
            assertEquals(0, server.count("/api/v1/assets"), "nothing is saved when the bytes never arrived");
            assertEquals(0, server.count("/files/"), "nor is anything committed");
        }
    }
}
