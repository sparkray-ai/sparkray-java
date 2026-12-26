package ai.sparkray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Every rejection at build time is one incident that will not happen in production. */
class ClientBuilderTest {

    @Test
    @DisplayName("plain HTTP is refused except on loopback, where a local test double needs it")
    void baseUrlScheme() {
        assertThrows(IllegalArgumentException.class,
                () -> SparkRayClient.builder().apiKey("k").baseUrl("http://api.example.test/v1").build());
        assertEquals("http://127.0.0.1:8080/api/v1",
                SparkRayClient.builder().apiKey("k").baseUrl("http://127.0.0.1:8080/api/v1").build().baseUrl());
        assertEquals("http://localhost:8080/api/v1",
                SparkRayClient.builder().apiKey("k").baseUrl("http://localhost:8080/api/v1").build().baseUrl());
        assertEquals("https://api.sparkray.ai/api/v1",
                SparkRayClient.builder().apiKey("k").baseUrl(URI.create("https://api.sparkray.ai/api/v1/")).build()
                        .baseUrl());
    }

    @Test
    @DisplayName("a base URL that is not usable as a root is refused, one reason at a time")
    void baseUrlShape() {
        assertThrows(IllegalArgumentException.class,
                () -> SparkRayClient.builder().apiKey("k").baseUrl("not-a-url"));
        assertThrows(IllegalArgumentException.class,
                () -> SparkRayClient.builder().apiKey("k").baseUrl("https://api.example.test/v1?token=x"));
        assertThrows(IllegalArgumentException.class,
                () -> SparkRayClient.builder().apiKey("k").baseUrl("https://api.example.test/v1#frag"));
        assertThrows(IllegalArgumentException.class,
                () -> SparkRayClient.builder().apiKey("k").baseUrl("https://user:pass@api.example.test/v1"));
    }

    @Test
    @DisplayName("a key with a line break in it is refused before it can split a request")
    void headerInjection() {
        assertThrows(IllegalArgumentException.class, () -> SparkRayClient.builder().apiKey("bad\r\nkey"));
        assertThrows(IllegalArgumentException.class, () -> SparkRayClient.builder().apiKey("  "));
        assertThrows(IllegalArgumentException.class, () -> SparkRayClient.builder().errorLanguage("en\r\nX: y"));
    }

    @Test
    @DisplayName("a client with no key is refused at build time, not at first call")
    void keyIsRequired() {
        assertThrows(IllegalStateException.class, () -> SparkRayClient.builder().build());
    }

    @Test
    @DisplayName("intervals and bounds are validated against each other, not just individually")
    void boundsAreValidated() {
        SparkRayClient.Builder builder = SparkRayClient.builder().apiKey("k");

        assertThrows(IllegalArgumentException.class, () -> builder.requestTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> builder.uploadTimeout(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> builder.streamIdleTimeout(Duration.ofSeconds(-1)));
        assertEquals(Duration.ZERO, builder.streamIdleTimeout(Duration.ZERO).build().streamIdleTimeout());
        assertThrows(IllegalArgumentException.class, () -> builder.maxRetries(-1));
        assertThrows(IllegalArgumentException.class, () -> builder.maxRetries(6));
        assertThrows(IllegalArgumentException.class,
                () -> builder.pollInterval(Duration.ofSeconds(10), Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class,
                () -> builder.retryDelays(Duration.ofSeconds(10), Duration.ofSeconds(1)));
    }

    @Test
    @DisplayName("the defaults are the ones the documentation promises")
    void defaults() {
        SparkRayClient client = SparkRayClient.builder().apiKey("k").build();

        assertEquals("https://api.sparkray.ai/api/v1", client.baseUrl());
        assertEquals(Duration.ofSeconds(30), client.requestTimeout());
        assertEquals(Duration.ofMinutes(10), client.uploadTimeout());
        assertEquals(Duration.ofMinutes(21), client.waitTimeout());
        assertEquals(Duration.ofMinutes(5), client.streamIdleTimeout());
        assertEquals(Duration.ofMinutes(5), SparkRayClient.DEFAULT_STREAM_IDLE_TIMEOUT);
        assertEquals(2, client.maxRetries());
        assertEquals(Duration.ofSeconds(20), SparkRayClient.DEFAULT_MAX_POLL_INTERVAL);
    }

    @Test
    @DisplayName("default clients reuse a shared HttpClient connection pool while custom clients stay isolated")
    void sharedDefaultHttpClientReuse() {
        SparkRayClient first = SparkRayClient.builder().apiKey("k1").build();
        SparkRayClient second = SparkRayClient.builder().apiKey("k2").build();
        assertSame(first.httpClient(), second.httpClient());

        HttpClient custom = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        SparkRayClient dedicated = SparkRayClient.builder().apiKey("k3").httpClient(custom).build();
        assertSame(custom, dedicated.httpClient());
    }
}
