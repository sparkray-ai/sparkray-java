package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The three upload steps, plus the two properties that can only fail silently: ticket headers are
 * forwarded verbatim, and the hop to object storage carries no API key. */
class MediaUploadTest {

    private static final String COMMITTED = """
            {"fileId":"fil_abc","status":"ready","bytes":4,"contentType":"image/png",
             "sha256":"0000000000000000000000000000000000000000000000000000000000000000",
             "uri":"sparkray://f/fil_abc","expiresAt":"2026-09-21T08:30:00Z","width":2,"height":2}""";

    private static StubServer uploadStub() throws Exception {
        StubServer server = new StubServer();
        server.on("/api/v1/common/upload-url", (request, exchange) -> StubServer.respond(exchange, 200,
                StubServer.envelope("""
                        {"fileId":"fil_abc","key":"sparkray://f/fil_abc",
                         "uploadUrl":"http://127.0.0.1:%d/storage/put?sig=abc","method":"PUT",
                         "headers":{"Content-Type":"image/png","x-amz-meta-owner":"acct_1","Content-Length":"999"},
                         "expiresAt":"2026-09-20T09:00:00Z","maxBytes":10485760}""".formatted(server.port()))));
        server.on("/storage/put", (request, exchange) -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.onData("/api/v1/files/", COMMITTED);
        return server;
    }

    @Test
    @DisplayName("the three steps run, and the committed URI is what goes into model input")
    void threeSteps() throws Exception {
        try (StubServer server = uploadStub()) {
            UploadedFile file = server.client().uploadBytes(new byte[] {1, 2, 3, 4}, UploadContentType.IMAGE_PNG);

            assertEquals("sparkray://f/fil_abc", file.uri());
            assertTrue(file.ready());
            assertEquals("/api/v1/files/fil_abc/commit", server.first("/files/").path());
            assertEquals("POST", server.first("/files/").method());
        }
    }

    @Test
    @DisplayName("ticket headers are forwarded verbatim; they are part of what the URL signed")
    void ticketHeadersForwardedVerbatim() throws Exception {
        try (StubServer server = uploadStub()) {
            server.client().uploadBytes(new byte[] {1, 2, 3, 4}, UploadContentType.IMAGE_PNG);

            StubServer.Recorded put = server.first("/storage/put");
            assertEquals("PUT", put.method());
            assertEquals("acct_1", put.header("x-amz-meta-owner"));
            assertEquals("image/png", put.header("Content-Type"));
            // Content-Length is set by the JDK itself to the real length of 4, not the
            // placeholder 999 carried in the ticket.
            assertEquals("4", put.header("Content-Length"));
        }
    }

    @Test
    @DisplayName("the storage hop carries no Authorization; the URL is itself the grant")
    void noKeyOnTheStorageHop() throws Exception {
        try (StubServer server = uploadStub()) {
            server.client().uploadBytes(new byte[] {1, 2, 3, 4}, UploadContentType.IMAGE_PNG);

            assertFalse(server.first("/storage/put").hasHeader("Authorization"));
            assertTrue(server.first("/upload-url").hasHeader("Authorization"),
                    "the API hop does need the key; only the storage hop does not");
        }
    }

    @Test
    @DisplayName("a declaration above the contract's 100 MiB, an empty one or a blank type is refused locally")
    void oversizedRefusedLocally() throws Exception {
        try (StubServer server = uploadStub()) {
            SparkRayClient client = server.client();

            assertEquals(104_857_600L, SparkRayClient.MAX_UPLOAD_BYTES, "bytes has maximum 104857600 in the contract");
            assertThrows(IllegalArgumentException.class,
                    () -> client.createUploadUrl(UploadContentType.IMAGE_PNG, SparkRayClient.MAX_UPLOAD_BYTES + 1));
            assertThrows(IllegalArgumentException.class,
                    () -> client.createUploadUrl("video/mp4", SparkRayClient.MAX_UPLOAD_BYTES + 1));
            assertThrows(IllegalArgumentException.class,
                    () -> client.createUploadUrl(UploadContentType.IMAGE_PNG, 0));
            assertThrows(IllegalArgumentException.class, () -> client.createUploadUrl("  ", 4));
            assertThrows(IllegalArgumentException.class, () -> client.createUploadUrl("image/png\r\nX: y", 4));
            assertEquals(0, server.count("/upload-url"), "none of them left the process");
        }
    }

    @Test
    @DisplayName("any media type string is sent as it is; the enum is only a convenience")
    void anyContentTypeString() throws Exception {
        try (StubServer server = uploadStub()) {
            SparkRayClient client = server.client();

            client.createUploadUrl("image/heic", 4);
            assertTrue(server.first("/upload-url").body().contains("\"contentType\":\"image/heic\""),
                    "a type outside the enum is not refused locally");

            UploadedFile file = client.uploadBytes(new byte[] {1, 2, 3, 4}, "model/gltf-binary");
            assertEquals("sparkray://f/fil_abc", file.uri());
            assertTrue(server.last("/upload-url").body().contains("\"contentType\":\"model/gltf-binary\""));
            assertTrue(server.last("/upload-url").body().contains("\"bytes\":4"));
        }
    }

    @Test
    @DisplayName("a PUT that storage refuses is an upload failure, with storage's own status on it")
    void storageRefusal() throws Exception {
        try (StubServer server = new StubServer()) {
            server.on("/api/v1/common/upload-url", (request, exchange) -> StubServer.respond(exchange, 200,
                    StubServer.envelope("""
                            {"fileId":"fil_abc","key":"sparkray://f/fil_abc",
                             "uploadUrl":"http://127.0.0.1:%d/storage/put?sig=abc","method":"PUT",
                             "headers":{"Content-Type":"image/png"},
                             "expiresAt":"2026-09-20T09:00:00Z","maxBytes":10485760}""".formatted(server.port()))));
            server.on("/storage/put", (request, exchange) -> {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
            });

            SparkRayUploadException failure = assertThrows(SparkRayUploadException.class,
                    () -> server.client().uploadBytes(new byte[] {1, 2, 3, 4}, UploadContentType.IMAGE_PNG));
            assertEquals(403, failure.httpStatus());
        }
    }

    @Test
    @DisplayName("uploadFile infers the media type from the extension, and says so when it cannot")
    void mediaTypeInference(@TempDir Path directory) throws Exception {
        try (StubServer server = uploadStub()) {
            Path png = Files.write(directory.resolve("reference.PNG"), new byte[] {1, 2, 3, 4});
            assertEquals("sparkray://f/fil_abc", server.client().uploadFile(png).uri());

            Path unknown = Files.write(directory.resolve("reference.heic"), new byte[] {1, 2, 3, 4});
            SparkRayClient client = server.client();
            assertThrows(IllegalArgumentException.class, () -> client.uploadFile(unknown));
        }
    }

    @Test
    @DisplayName("media types resolve from a string and from a file name, and reject the rest")
    void contentTypeLookup() {
        assertEquals(UploadContentType.IMAGE_PNG, UploadContentType.fromMediaType("image/png"));
        assertEquals(UploadContentType.IMAGE_JPEG, UploadContentType.fromMediaType("IMAGE/JPEG"));
        assertThrows(IllegalArgumentException.class, () -> UploadContentType.fromMediaType("image/png; charset=x"));
        assertThrows(IllegalArgumentException.class, () -> UploadContentType.fromMediaType("image/heic"));

        assertEquals(Optional.of(UploadContentType.VIDEO_MP4), UploadContentType.fromFileName("clip.mp4"));
        assertEquals(Optional.of(UploadContentType.IMAGE_JPEG), UploadContentType.fromFileName("/a/b/c.JPG"));
        assertEquals(Optional.empty(), UploadContentType.fromFileName("noextension"));
        assertEquals(Optional.empty(), UploadContentType.fromFileName("trailing."));
        assertEquals(Optional.empty(), UploadContentType.fromFileName(null));

        assertEquals(SparkRayClient.MAX_UPLOAD_BYTES, UploadContentType.IMAGE_PNG.maxBytes());
        assertEquals(SparkRayClient.MAX_UPLOAD_BYTES, UploadContentType.AUDIO_WAV.maxBytes(),
                "the contract has one upload ceiling, not one per type");
    }

    @Test
    @DisplayName("reference documents resolve from their extension and share the upload ceiling")
    void documentTypes() {
        assertEquals(Optional.of(UploadContentType.APPLICATION_PDF), UploadContentType.fromFileName("brief.PDF"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_DOCX), UploadContentType.fromFileName("a.docx"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_MSWORD), UploadContentType.fromFileName("a.doc"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_XLSX), UploadContentType.fromFileName("a.xlsx"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_MS_EXCEL), UploadContentType.fromFileName("a.xls"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_PPTX), UploadContentType.fromFileName("a.pptx"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_MS_POWERPOINT),
                UploadContentType.fromFileName("a.ppt"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_KEYNOTE), UploadContentType.fromFileName("a.key"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_PAGES), UploadContentType.fromFileName("a.pages"));
        assertEquals(Optional.of(UploadContentType.APPLICATION_NUMBERS), UploadContentType.fromFileName("a.numbers"));
        assertEquals(Optional.of(UploadContentType.TEXT_PLAIN), UploadContentType.fromFileName("a.txt"));
        assertEquals(Optional.of(UploadContentType.TEXT_MARKDOWN), UploadContentType.fromFileName("a.md"));
        assertEquals(Optional.of(UploadContentType.TEXT_MARKDOWN), UploadContentType.fromFileName("a.markdown"));
        assertEquals(UploadContentType.TEXT_MARKDOWN, UploadContentType.fromMediaType("text/markdown"));

        assertEquals(SparkRayClient.MAX_UPLOAD_BYTES, UploadContentType.APPLICATION_PDF.maxBytes());
        assertTrue(UploadContentType.APPLICATION_PDF.document());
        assertTrue(UploadContentType.TEXT_PLAIN.document());
        assertFalse(UploadContentType.IMAGE_PNG.document());
        assertFalse(UploadContentType.VIDEO_MP4.document());
        assertFalse(UploadContentType.AUDIO_WAV.document());
    }

    @Test
    @DisplayName("a 20 MiB PDF is not refused locally and is declared as application/pdf")
    void documentTicket() throws Exception {
        try (StubServer server = uploadStub()) {
            server.client().createUploadUrl(UploadContentType.APPLICATION_PDF, 20L * 1024 * 1024);

            String body = server.first("/upload-url").body();
            assertTrue(body.contains("\"contentType\":\"application/pdf\""), body);
            assertTrue(body.contains("\"bytes\":20971520"), body);
        }
    }

    @Test
    @DisplayName("LoRA weights map from .safetensors to application/octet-stream, under the same ceiling")
    void loraWeights() throws Exception {
        assertEquals(Optional.of(UploadContentType.APPLICATION_OCTET_STREAM),
                UploadContentType.fromFileName("style-v2.SAFETENSORS"));
        assertEquals(UploadContentType.APPLICATION_OCTET_STREAM,
                UploadContentType.fromMediaType("application/octet-stream"));
        assertEquals(SparkRayClient.MAX_UPLOAD_BYTES, UploadContentType.APPLICATION_OCTET_STREAM.maxBytes());
        assertFalse(UploadContentType.APPLICATION_OCTET_STREAM.document(),
                "weights are not a reference document, whatever their media type looks like");

        try (StubServer server = uploadStub()) {
            SparkRayClient client = server.client();

            client.createUploadUrl(UploadContentType.APPLICATION_OCTET_STREAM, SparkRayClient.MAX_UPLOAD_BYTES);
            String body = server.first("/upload-url").body();
            assertTrue(body.contains("\"contentType\":\"application/octet-stream\""), body);
            assertTrue(body.contains("\"bytes\":104857600"), "exactly the ceiling is allowed: " + body);

            assertThrows(IllegalArgumentException.class,
                    () -> client.createUploadUrl(UploadContentType.APPLICATION_OCTET_STREAM,
                            SparkRayClient.MAX_UPLOAD_BYTES + 1));
            assertEquals(1, server.count("/upload-url"), "the oversized declaration never left the process");
        }
    }

    @Test
    @DisplayName("every type the contract accepts can be inferred from some file extension")
    void everyTypeHasAnExtension() {
        for (UploadContentType type : UploadContentType.values()) {
            assertTrue(UploadContentType.byExtension().containsValue(type),
                    type + " has no extension, so uploadFile(path) would refuse a file the service takes");
        }
    }

    @Test
    @DisplayName("uploadFile streams the file's exact bytes from disk, with the real length")
    void uploadFileStreamsTheFile(@TempDir Path directory) throws Exception {
        byte[] content = new byte[64 * 1024 + 7];
        // ASCII only, so the stub's text recording of the body is lossless and a byte-level
        // difference cannot hide behind a replacement character.
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) ('a' + i % 26);
        }
        Path png = Files.write(directory.resolve("big.png"), content);
        try (StubServer server = uploadStub()) {
            server.client().uploadFile(png);

            assertTrue(server.first("/upload-url").body().contains("\"bytes\":" + content.length));
            StubServer.Recorded put = server.first("/storage/put");
            assertEquals(Integer.toString(content.length), put.header("Content-Length"));
            assertEquals(new String(content, java.nio.charset.StandardCharsets.US_ASCII), put.body(),
                    "what reached storage is the file, byte for byte");
        }
    }

    @Test
    @DisplayName("a file that cannot be read claims no upload ticket")
    void unreadableFileClaimsNoTicket(@TempDir Path directory) throws Exception {
        try (StubServer server = uploadStub()) {
            Path missing = directory.resolve("missing.png");

            assertThrows(java.io.IOException.class, () -> server.client().uploadFile(missing));
            assertEquals(0, server.count("/upload-url"));
        }
    }

    @Test
    @DisplayName("importFile posts the URL, adds the token only when given, and returns the stored file")
    void importFile() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/files/import", COMMITTED)) {
            SparkRayClient client = server.client();
            String weights = "https://huggingface.co/example/style-lora/resolve/main/style.safetensors";

            UploadedFile file = client.importFile(weights);
            assertEquals("sparkray://f/fil_abc", file.uri());
            assertTrue(file.ready());
            StubServer.Recorded first = server.first("/files/import");
            assertEquals("POST", first.method());
            assertEquals("/api/v1/files/import", first.path());
            assertEquals("{\"url\":\"" + weights + "\"}", first.body(), "no token field when none was given");

            client.importFile(weights, "hf_test_0000");
            assertEquals("{\"url\":\"" + weights + "\",\"token\":\"hf_test_0000\"}",
                    server.last("/files/import").body());

            assertThrows(IllegalArgumentException.class, () -> client.importFile(" "));
            assertThrows(IllegalArgumentException.class, () -> client.importFile(weights, ""),
                    "a blank token is a mistake to report, not one to drop silently");
            assertEquals(2, server.count("/files/import"), "the refused calls never left the process");
        }
    }

    @Test
    @DisplayName("a failed import is surfaced at once and not retried: each attempt is a fresh download")
    void importFileIsNotRetried() throws Exception {
        try (StubServer server = new StubServer().on("/api/v1/files/import", (request, exchange) ->
                StubServer.respond(exchange, 502, "{\"code\":502,\"msg\":\"remote download failed\","
                        + "\"request_id\":\"req_import\"}"))) {
            SparkRayApiException failure = assertThrows(SparkRayApiException.class,
                    () -> server.client().importFile("https://example.test/style.safetensors"));

            assertEquals(502, failure.httpStatus());
            assertEquals("req_import", failure.requestId());
            assertEquals(1, server.count("/files/import"));
        }
    }

    @Test
    @DisplayName("a download URL can be minted for a named output")
    void downloadUrl() throws Exception {
        try (StubServer server = new StubServer().onData("/api/v1/common/download-url", """
                {"key":"out-0","url":"https://cdn.example.test/a.png?sig=y",
                 "expiresAt":"2026-09-20T09:20:00Z"}""")) {
            DownloadTicket ticket = server.client().createDownloadUrl("task_123", "out-0");

            assertEquals("https://cdn.example.test/a.png?sig=y", ticket.url());
            assertTrue(server.first("download-url").body().contains("\"key\":\"out-0\""));

            server.client().createDownloadUrl("task_123");
            assertFalse(server.last("download-url").body().contains("\"key\""),
                    "no key means the first output, and an empty key is not sent");
        }
    }
}
