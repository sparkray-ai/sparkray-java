package ai.sparkray;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.Module;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongConsumer;

/**
 * Java client for the SparkRay generation platform.
 *
 * <p>SparkRay is predominantly image, video and audio generation. Its text models are served
 * through the OpenAI- and Anthropic-compatible endpoints under {@code /v1}, where existing SDKs for
 * those protocols work by changing only the base URL, so this client does not duplicate them. What it does cover is the part
 * that has no standard client: the asynchronous media task, from catalogue lookup and price quote
 * through submission, polling, retry and content destruction, plus direct media upload, download
 * URLs and callback signature verification. Upload is also how a local image, video or audio file
 * reaches a chat model: send the {@code sparkray://f/...} URI that {@link #uploadFile} returns in an
 * {@code image_url}, {@code video_url} or {@code audio_url} content part.
 *
 * <p>For a text model without another SDK, {@link #streamText(String, Map, java.util.function.Consumer)}
 * streams one answer over the job surface.
 *
 * <p>Files used again and again belong in the asset library, {@link #assets()}: a saved file keeps
 * a stable {@code sparkray://a/...} reference until it is deleted, where an upload's {@code sparkray://f/}
 * URI lasts one day.
 *
 * <h2>Dependencies</h2>
 * Jackson ({@code com.fasterxml.jackson.core:jackson-databind}) for JSON, and the JDK's own
 * {@link java.net.http.HttpClient} for transport. Nothing else.
 *
 * <h2>Getting started</h2>
 * <pre>{@code
 * SparkRayClient client = SparkRayClient.builder().apiKeyFromEnvironment().build();
 *
 * CreateTaskRequest request = CreateTaskRequest.of(
 *         "publisher/model/text-to-image", Map.of("prompt", "a paper-cut city at dusk"));
 *
 * TaskQuote quote = client.quote(request);                       // free; reserves nothing
 * QuoteCheck check = SpendGuard.check(quote, new BigDecimal("0.50"));   // fails closed
 * AcceptedTask accepted = client.createTask(                     // paid: funds are held here
 *         request.withExpectedCost(check), null);
 * TaskRecord task = client.waitForTerminal(accepted.taskId());
 *
 * task.outputText().ifPresent(...);                              // some endpoints answer in text
 * for (TaskAsset asset : task.assets()) { asset.url().ifPresent(...); }
 * }</pre>
 *
 * <h2>Costs</h2>
 * Methods that move money say so in their own documentation. In short: {@link #quote} and every
 * read are free, {@link #createTask(CreateTaskRequest, String) createTask}, {@link #retryTask} and
 * {@link #run(CreateTaskRequest, BigDecimal) run} place a hold and lead to
 * a charge, and {@link #purgeTask} destroys content without touching the ledger.
 *
 * <h2>Errors</h2>
 * Every failure is a {@link SparkRayException}, which is sealed, so a caller can switch over the
 * whole taxonomy, and {@link SparkRayException#kind()} names the failure the same way whichever of
 * the two response dialects reported it. {@link SparkRayApiException} carries the HTTP status, the
 * job surface's business code, the unified surface's {@code error.type} / {@code error.code}, the
 * request ID to quote to support, and {@code Retry-After} when the service sent one.
 *
 * <h2>Thread safety</h2>
 * Instances are immutable and safe to share. Build one per process and reuse it; instances built
 * with the default connect timeout also reuse a shared process-wide {@link HttpClient} connection
 * pool unless a custom {@link HttpClient} is supplied via {@link Builder#httpClient(HttpClient)}.
 *
 * @see <a href="https://sparkray.ai/docs/openapi.yaml">The OpenAPI contract this client implements</a>
 */
public final class SparkRayClient {

    /** Production API root. */
    public static final URI DEFAULT_BASE_URL = URI.create("https://api.sparkray.ai/api/v1");

    /** Default TCP connect budget. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** Default budget for one API call. Generation is asynchronous, so no call waits on a model. */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    /**
     * Default budget for {@link #createTask(CreateTaskRequest, String)}, {@link #retryTask} and the
     * create inside {@link #run(CreateTaskRequest, BigDecimal)}: 40 seconds, because the service can
     * take almost 30 to accept a task and hanging up early loses its answer. A
     * {@link Builder#requestTimeout(Duration)} set on the builder applies to creates as well and
     * replaces this.
     */
    public static final Duration DEFAULT_CREATE_TIMEOUT = Duration.ofSeconds(40);

    /**
     * Default budget for {@link #enhancePrompt(EnhancePromptRequest, String)}: 50 seconds. The service
     * rewrites while the call waits and can try for 40 seconds before it gives up; hanging up early
     * loses a result it may charge. A {@link Builder#requestTimeout(Duration)} set on the builder
     * replaces this as well.
     */
    public static final Duration DEFAULT_ENHANCE_TIMEOUT = Duration.ofSeconds(50);

    /**
     * Default idle budget for {@link #streamText(String, Map, Consumer)}, covering both the wait
     * for response headers and the gap between consecutive SSE events: 5 minutes, so reasoning
     * models that pause longer than {@link #DEFAULT_REQUEST_TIMEOUT} before emitting tokens are not
     * cut off mid-stream.
     */
    public static final Duration DEFAULT_STREAM_IDLE_TIMEOUT = Duration.ofMinutes(5);

    /**
     * Default budget for the leg that moves upload bytes.
     *
     * <p>Deliberately far longer than {@link #DEFAULT_REQUEST_TIMEOUT}: an upload may be up to
     * {@link #MAX_UPLOAD_BYTES}, which 30 seconds only covers on a fast link. A shared budget would
     * cut large transfers halfway and report it as a local timeout, which reads like a network
     * fault but is the client severing its own connection.
     */
    public static final Duration DEFAULT_UPLOAD_TIMEOUT = Duration.ofMinutes(10);

    /**
     * The largest size an upload ticket may declare, 100 MiB ({@code bytes} in the API contract's
     * upload request). A larger declaration is refused locally, before any request.
     */
    public static final long MAX_UPLOAD_BYTES = 104_857_600L;

    /**
     * Fallback bound for {@link #waitForTerminal(String)} when no wait timeout was configured and
     * the task's {@code deadlineAt} is not known yet: the service's 20-minute task deadline plus a
     * 60-second grace. Once a record is read, its {@code deadlineAt} plus the grace is used instead.
     */
    public static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofMinutes(21);

    /** Added to a task's {@code deadlineAt} to bound a wait that has no explicit timeout. */
    private static final Duration WAIT_GRACE = Duration.ofSeconds(60);

    /** A {@code Retry-After} longer than this is surfaced as the error instead of slept through. */
    private static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(60);

    /** Default first polling interval. */
    public static final Duration DEFAULT_INITIAL_POLL_INTERVAL = Duration.ofSeconds(2);

    /** Default ceiling for the polling interval as it backs off progressively. */
    public static final Duration DEFAULT_MAX_POLL_INTERVAL = Duration.ofSeconds(20);

    private static final long MIN_POLL_AFTER_HINT_MILLIS = 500L;
    private static final long MAX_POLL_AFTER_HINT_MILLIS = 30_000L;
    private static final long MAX_PARSED_RETRY_AFTER_SECONDS = 365L * 24L * 3600L;
    private static final Duration MAX_PARSED_RETRY_AFTER = Duration.ofSeconds(MAX_PARSED_RETRY_AFTER_SECONDS);

    /**
     * The smallest remaining budget that still justifies one more poll.
     *
     * Below this, {@code waitForTerminal} stops early and reports the wait timeout — which carries
     * the task id — rather than letting a near-zero request timeout surface as a plain transport
     * timeout that does not.
     */
    private static final Duration MIN_POLL_BUDGET = Duration.ofSeconds(1);

    /** Default first retry delay, before jitter. */
    public static final Duration DEFAULT_RETRY_BASE_DELAY = Duration.ofMillis(500);

    /** Default ceiling for one retry delay. */
    public static final Duration DEFAULT_MAX_RETRY_DELAY = Duration.ofSeconds(8);

    /** Default automatic retries per call. */
    public static final int DEFAULT_MAX_RETRIES = 2;

    /**
     * The largest API response body this client will buffer, 8 MiB.
     *
     * <p><b>Not a contract limit.</b> Nothing in the OpenAPI document bounds a response, and the
     * service has no reason to approach this number: the largest thing it sends is
     * {@code listModels} with every input schema included, which is orders of magnitude below it.
     * The bound exists for the other case — a broken proxy, a captive portal or a hijacked
     * response that streams bytes without end. Without a ceiling, reading such a response is an
     * unbounded allocation in the caller's process, and it looks exactly like a slow download
     * until the heap is gone.
     *
     * <p>The value is 8 MiB because that is what the Go client uses, so a response accepted by one
     * client is accepted by the other. The TypeScript client stops at 4 MiB; the two differ, and
     * that difference is deliberate rather than an oversight to be tidied up here.
     */
    public static final long MAX_RESPONSE_BYTES = 8L * 1024 * 1024;

    /** Environment variable read by {@link Builder#apiKeyFromEnvironment()}. */
    public static final String API_KEY_ENVIRONMENT_VARIABLE = "SPARKRAY_API_KEY";

    /** Environment variable read by {@link Builder#baseUrlFromEnvironment()}. */
    public static final String BASE_URL_ENVIRONMENT_VARIABLE = "SPARKRAY_API_BASE_URL";

    // Read from the JAR manifest's Implementation-Version rather than keeping a second copy in
    // source. A hard-coded copy eventually drifts from the released version, and it happens to be
    // what lands in the User-Agent — the one thing that tells us which release a caller is
    // actually running when something goes wrong.
    private static final String CLIENT_VERSION = readImplementationVersion();
    private static final String USER_AGENT = "SparkRay-Java/" + CLIENT_VERSION;

    // Logging goes through the JDK's own System.Logger: a published library has no business
    // picking a logging framework for its users, nor writing to stdout. Binding this to SLF4J or
    // Log4j is the caller's decision, made at runtime.
    private static final System.Logger LOG = System.getLogger(SparkRayClient.class.getName());

    // java.net.http manages these headers itself; setting them throws IllegalArgumentException.
    private static final Set<String> HEADERS_MANAGED_BY_THE_JDK =
            Set.of("connection", "content-length", "expect", "host", "upgrade");

    // Lazily initialized shared HttpClient so multiple default SparkRayClient instances reuse one
    // connection pool and selector thread instead of leaking a new HttpClient per instance.
    private static final class DefaultHttpClientHolder {
        static final HttpClient INSTANCE = HttpClient.newBuilder()
                .connectTimeout(DEFAULT_CONNECT_TIMEOUT)
                // Never follow redirects: following one forwards the Authorization header verbatim
                // to whatever host the response happens to name.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    // Shared daemon scheduler guarding per-read SSE idle timeouts without holding the JVM open.
    // Remove-on-cancel ensures cancelled per-line timers unlink immediately instead of retaining
    // references to completed stream handles until their deadline expires.
    private static final ScheduledExecutorService STREAM_IDLE_SCHEDULER = createStreamIdleScheduler();

    private static ScheduledExecutorService createStreamIdleScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "sparkray-stream-idle");
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * The client version, as reported in {@code User-Agent}.
     *
     * <p>Read from the {@code Implementation-Version} entry of the JAR manifest, so it is whatever
     * the build published. Outside a packaged JAR, for instance when running from class files,
     * there is no manifest to read and the value is {@code dev}.
     *
     * @return the published version, or {@code dev} when running outside a packaged JAR
     */
    public static String version() {
        return CLIENT_VERSION;
    }

    private static String readImplementationVersion() {
        Package descriptor = SparkRayClient.class.getPackage();
        String version = descriptor == null ? null : descriptor.getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version;
    }

    // ── JSON mapping ────────────────────────────────────────────────────

    /**
     * Jackson module for the types this client exchanges.
     *
     * <p>Registered automatically on the client's own mapper. It is public so that an application
     * that decodes a webhook body itself, or persists a {@link TaskRecord}, can configure its own
     * {@link ObjectMapper} the same way.
     *
     * <p>It exists so the client can expose {@link Instant} and {@link java.time.LocalDate} rather
     * than raw strings without pulling in {@code jackson-datatype-jsr310}: the service emits RFC
     * 3339 timestamps and plain calendar dates, and those two types are all of it, so a second
     * artifact would not earn its place.
     *
     * <p>The return type is Jackson's own {@link Module}, which is also why this library does not
     * shade Jackson: a shaded module would be an internal type no caller could register.
     *
     * @return a fresh module instance
     */
    public static Module jacksonModule() {
        return SparkRayJson.module();
    }

    /**
     * A mapper configured the way this client configures its own.
     *
     * @return a new, independently configurable mapper
     */
    public static ObjectMapper newObjectMapper() {
        return SparkRayJson.newMapper();
    }

    // ── Construction ────────────────────────────────────────────────────

    private final String apiKey;
    private final String baseUrl;
    // The unified task endpoints live under /v1 on the same host, beside the job surface's
    // /api/v1. They resolve against the base URL with its trailing /api/v1 removed.
    private final String rootUrl;
    private final Duration requestTimeout;
    private final Duration createTimeout;
    private final Duration enhanceTimeout;
    private final Duration uploadTimeout;
    private final Duration waitTimeout;
    private final boolean waitTimeoutConfigured;
    private final Duration initialPollInterval;
    private final Duration maxPollInterval;
    private final boolean pollIntervalConfigured;
    private final Duration retryBaseDelay;
    private final Duration maxRetryDelay;
    private final int maxRetries;
    private final String errorLanguage;
    private final HttpClient http;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final DoubleSupplier random;
    private final LongConsumer sleeper;
    private final long streamMaxLineBytes;
    private final Duration streamIdleTimeout;
    private final SparkRayAssets assets;

    private SparkRayClient(Builder builder) {
        this.apiKey = builder.apiKey;
        this.baseUrl = builder.baseUrl;
        this.rootUrl = baseUrl.endsWith("/api/v1") ? baseUrl.substring(0, baseUrl.length() - "/api/v1".length())
                : baseUrl;
        this.requestTimeout = builder.requestTimeout;
        this.createTimeout = builder.requestTimeoutConfigured ? builder.requestTimeout : DEFAULT_CREATE_TIMEOUT;
        this.enhanceTimeout = builder.requestTimeoutConfigured ? builder.requestTimeout : DEFAULT_ENHANCE_TIMEOUT;
        this.uploadTimeout = builder.uploadTimeout;
        this.waitTimeout = builder.waitTimeout;
        this.waitTimeoutConfigured = builder.waitTimeoutConfigured;
        this.initialPollInterval = builder.initialPollInterval;
        this.maxPollInterval = builder.maxPollInterval;
        this.pollIntervalConfigured = builder.pollIntervalConfigured;
        this.retryBaseDelay = builder.retryBaseDelay;
        this.maxRetryDelay = builder.maxRetryDelay;
        this.maxRetries = builder.maxRetries;
        this.errorLanguage = builder.errorLanguage;
        this.mapper = builder.objectMapper == null ? SparkRayJson.DEFAULT : builder.objectMapper;
        this.clock = builder.clock;
        this.random = builder.random;
        this.sleeper = builder.sleeper;
        this.streamMaxLineBytes = builder.streamMaxLineBytes;
        this.streamIdleTimeout = builder.streamIdleTimeout;
        if (builder.httpClient != null) {
            this.http = builder.httpClient;
        } else if (builder.connectTimeout.equals(DEFAULT_CONNECT_TIMEOUT)) {
            this.http = DefaultHttpClientHolder.INSTANCE;
        } else {
            this.http = HttpClient.newBuilder()
                    .connectTimeout(builder.connectTimeout)
                    // Never follow redirects: following one forwards the Authorization
                    // header verbatim to whatever host the response happens to name.
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }
        this.assets = new SparkRayAssets(this);
    }

    /**
     * Starts building a client.
     *
     * @return a builder with production defaults and no key set
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds {@link SparkRayClient} instances.
     *
     * <p>Every timeout, interval and retry bound is settable, because the defaults are tuned for an
     * interactive service call and a batch job has different needs.
     *
     * <p>Nested in its product on purpose, as {@code HttpClient.Builder} is: the builder has no
     * meaning apart from the type it builds, and {@code SparkRayClient.Builder} is the name callers
     * already expect to write.
     */
    public static final class Builder {

        private String apiKey;
        private String baseUrl = DEFAULT_BASE_URL.toString();
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
        private boolean requestTimeoutConfigured;
        private Duration uploadTimeout = DEFAULT_UPLOAD_TIMEOUT;
        private Duration waitTimeout = DEFAULT_WAIT_TIMEOUT;
        private boolean waitTimeoutConfigured;
        private Duration initialPollInterval = DEFAULT_INITIAL_POLL_INTERVAL;
        private Duration maxPollInterval = DEFAULT_MAX_POLL_INTERVAL;
        private boolean pollIntervalConfigured;
        private Duration retryBaseDelay = DEFAULT_RETRY_BASE_DELAY;
        private Duration maxRetryDelay = DEFAULT_MAX_RETRY_DELAY;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private String errorLanguage = "en";
        private HttpClient httpClient;
        private ObjectMapper objectMapper;
        private Clock clock = Clock.systemUTC();
        private DoubleSupplier random = () -> ThreadLocalRandom.current().nextDouble();
        private LongConsumer sleeper = Internal::sleep;
        private long streamMaxLineBytes = MAX_RESPONSE_BYTES;
        private Duration streamIdleTimeout = DEFAULT_STREAM_IDLE_TIMEOUT;

        private Builder() {
        }

        /**
         * Sets the API key.
         *
         * <p>Intended for keys that arrive from a secrets manager or a configuration service at
         * runtime. A key written into source is a key in version control, in build artifacts and in
         * every clone of the repository; prefer {@link #apiKeyFromEnvironment()} or fetch it from
         * whatever vault the deployment already has.
         *
         * @param apiKey the key, of the form {@code sk-sr-...}
         * @return this builder
         * @throws IllegalArgumentException when the key is blank or contains a line break
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = Internal.requireHeaderValue(apiKey, "apiKey");
            return this;
        }

        /**
         * Reads the API key from the {@value SparkRayClient#API_KEY_ENVIRONMENT_VARIABLE} environment
         * variable.
         *
         * @return this builder
         * @throws IllegalStateException when the variable is unset or blank
         */
        public Builder apiKeyFromEnvironment() {
            String value = System.getenv(API_KEY_ENVIRONMENT_VARIABLE);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException(API_KEY_ENVIRONMENT_VARIABLE + " is not set");
            }
            return apiKey(value.trim());
        }

        /**
         * Overrides the API root.
         *
         * @param baseUrl an absolute HTTPS URL with no query or fragment; plain HTTP is accepted
         *                only for loopback addresses, so that a local test double is possible
         *                without making an unencrypted production call possible
         * @return this builder
         * @throws IllegalArgumentException when the URL is not usable as an API root
         */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = Internal.normalizeBaseUrl(baseUrl);
            return this;
        }

        /**
         * Overrides the API root.
         *
         * @param baseUrl an absolute HTTPS URL
         * @return this builder
         * @throws IllegalArgumentException when the URL is not usable as an API root
         */
        public Builder baseUrl(URI baseUrl) {
            return baseUrl(Objects.requireNonNull(baseUrl, "baseUrl").toString());
        }

        /**
         * Reads the API root from the {@value SparkRayClient#BASE_URL_ENVIRONMENT_VARIABLE}
         * environment variable, leaving the default in place when it is unset.
         *
         * @return this builder
         * @throws IllegalArgumentException when the variable holds an unusable URL
         */
        public Builder baseUrlFromEnvironment() {
            String value = System.getenv(BASE_URL_ENVIRONMENT_VARIABLE);
            return value == null || value.isBlank() ? this : baseUrl(value.trim());
        }

        /**
         * Sets the TCP connect budget. Ignored when {@link #httpClient(HttpClient)} supplies a
         * client, which carries its own.
         *
         * @param connectTimeout a positive duration
         * @return this builder
         * @throws IllegalArgumentException when the duration is not positive
         */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = Internal.requirePositive(connectTimeout, "connectTimeout");
            return this;
        }

        /**
         * Sets the budget for one API call, retries included. Without it, creates get
         * {@link SparkRayClient#DEFAULT_CREATE_TIMEOUT}, prompt rewrites
         * {@link SparkRayClient#DEFAULT_ENHANCE_TIMEOUT} and every other call
         * {@link SparkRayClient#DEFAULT_REQUEST_TIMEOUT}.
         *
         * @param requestTimeout a positive duration
         * @return this builder
         * @throws IllegalArgumentException when the duration is not positive
         */
        public Builder requestTimeout(Duration requestTimeout) {
            this.requestTimeout = Internal.requirePositive(requestTimeout, "requestTimeout");
            this.requestTimeoutConfigured = true;
            return this;
        }

        /**
         * Sets the budget for the upload leg that moves bytes to object storage.
         *
         * @param uploadTimeout a positive duration
         * @return this builder
         * @throws IllegalArgumentException when the duration is not positive
         */
        public Builder uploadTimeout(Duration uploadTimeout) {
            this.uploadTimeout = Internal.requirePositive(uploadTimeout, "uploadTimeout");
            return this;
        }

        /**
         * Sets the default polling budget for {@link SparkRayClient#waitForTerminal(String)}.
         *
         * <p>Unset, a wait lasts until the task's {@code deadlineAt} plus 60 seconds.
         *
         * @param waitTimeout a positive duration
         * @return this builder
         * @throws IllegalArgumentException when the duration is not positive
         */
        public Builder waitTimeout(Duration waitTimeout) {
            this.waitTimeout = Internal.requirePositive(waitTimeout, "waitTimeout");
            this.waitTimeoutConfigured = true;
            return this;
        }

        /**
         * Sets the polling interval range. The interval starts at {@code initial}, grows by half
         * each round and stops at {@code max}.
         *
         * @param initial first interval
         * @param max     ceiling, not below {@code initial}
         * @return this builder
         * @throws IllegalArgumentException when either is not positive, or {@code max} is smaller
         *                                  than {@code initial}
         */
        public Builder pollInterval(Duration initial, Duration max) {
            Internal.requirePositive(initial, "initial");
            Internal.requirePositive(max, "max");
            if (max.compareTo(initial) < 0) {
                throw new IllegalArgumentException("max poll interval must not be smaller than the initial one");
            }
            this.initialPollInterval = initial;
            this.maxPollInterval = max;
            this.pollIntervalConfigured = true;
            return this;
        }

        /**
         * Sets the idle budget for {@link SparkRayClient#streamText(String, Map, Consumer)},
         * covering both the wait for response headers and the gap between consecutive SSE lines.
         *
         * <p>Pass {@link Duration#ZERO} to disable the idle timeout and wait without a per-read
         * cutoff for slow reasoning streams.
         *
         * @param streamIdleTimeout a non-negative duration; {@link Duration#ZERO} disables the
         *                          idle timeout
         * @return this builder
         * @throws NullPointerException     when {@code streamIdleTimeout} is null
         * @throws IllegalArgumentException when {@code streamIdleTimeout} is negative
         */
        public Builder streamIdleTimeout(Duration streamIdleTimeout) {
            Objects.requireNonNull(streamIdleTimeout, "streamIdleTimeout");
            if (streamIdleTimeout.isNegative()) {
                throw new IllegalArgumentException("streamIdleTimeout must not be negative");
            }
            this.streamIdleTimeout = streamIdleTimeout;
            return this;
        }

        /**
         * Sets how many times a retryable call is retried automatically.
         *
         * @param maxRetries 0 to 5; 0 disables automatic retries
         * @return this builder
         * @throws IllegalArgumentException when outside that range
         */
        public Builder maxRetries(int maxRetries) {
            if (maxRetries < 0 || maxRetries > 5) {
                throw new IllegalArgumentException("maxRetries must be between 0 and 5");
            }
            this.maxRetries = maxRetries;
            return this;
        }

        /**
         * Sets the retry backoff range. Delays double from {@code base} and are capped at
         * {@code max}, with jitter applied so that clients started by one event do not retry in
         * lockstep. A {@code Retry-After} from the service always wins over both.
         *
         * @param base first delay
         * @param max  ceiling, not below {@code base}
         * @return this builder
         * @throws IllegalArgumentException when either is not positive, or {@code max} is smaller
         *                                  than {@code base}
         */
        public Builder retryDelays(Duration base, Duration max) {
            Internal.requirePositive(base, "base");
            Internal.requirePositive(max, "max");
            if (max.compareTo(base) < 0) {
                throw new IllegalArgumentException("max retry delay must not be smaller than the base delay");
            }
            this.retryBaseDelay = base;
            this.maxRetryDelay = max;
            return this;
        }

        /**
         * Selects the language of error text.
         *
         * <p>Sent as {@code Accept-Language}. Affects {@code msg} and a task's
         * {@code errorMessage} only; codes never change with the language, which is why code is
         * what client logic branches on.
         *
         * @param errorLanguage one of {@code en}, {@code ja}, {@code ko}, {@code de}, {@code fr},
         *                      {@code es}, {@code pt-BR}, {@code ru}, {@code it}, {@code pl}
         * @return this builder
         * @throws IllegalArgumentException when blank
         */
        public Builder errorLanguage(String errorLanguage) {
            this.errorLanguage = Internal.requireHeaderValue(errorLanguage, "errorLanguage");
            return this;
        }

        /**
         * Supplies the HTTP client, for callers that need a proxy, a custom SSL context, a specific
         * executor or a shared connection pool.
         *
         * <p>Configure it with redirects disabled. A followed redirect re-sends the
         * {@code Authorization} header to a host named by the response.
         *
         * @param httpClient the client to use
         * @return this builder
         */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
            return this;
        }

        /**
         * Supplies the JSON mapper.
         *
         * <p>It must have {@link SparkRayClient#jacksonModule()} registered and should ignore unknown
         * properties, or responses from a newer service version will fail to map. Start from
         * {@link SparkRayClient#newObjectMapper()} and adjust.
         *
         * @param objectMapper the mapper to use
         * @return this builder
         */
        public Builder objectMapper(ObjectMapper objectMapper) {
            this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
            return this;
        }

        /**
         * Supplies the clock used for timeouts, backoff and expiry checks. Intended for tests.
         *
         * @param clock the clock to read
         * @return this builder
         */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        // Package-private hooks for deterministic unit tests without sleeping real seconds.
        Builder randomSupplier(DoubleSupplier random) {
            this.random = Objects.requireNonNull(random, "random");
            return this;
        }

        Builder sleeper(LongConsumer sleeper) {
            this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
            return this;
        }

        Builder streamMaxLineBytes(long limit) {
            if (limit <= 0) {
                throw new IllegalArgumentException("streamMaxLineBytes must be positive");
            }
            this.streamMaxLineBytes = limit;
            return this;
        }

        /**
         * Builds the client.
         *
         * @return a new immutable, thread-safe client
         * @throws IllegalStateException when no API key was supplied
         */
        public SparkRayClient build() {
            if (apiKey == null) {
                throw new IllegalStateException(
                        "an API key is required; call apiKey(String) or apiKeyFromEnvironment()");
            }
            return new SparkRayClient(this);
        }
    }

    /**
     * The API root this client calls, without a trailing slash.
     *
     * @return the configured root, with any trailing slash removed
     */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * The budget for one API call other than a create or a prompt rewrite; see
     * {@link #DEFAULT_CREATE_TIMEOUT} and {@link #DEFAULT_ENHANCE_TIMEOUT}.
     *
     * @return the configured per-call budget
     */
    public Duration requestTimeout() {
        return requestTimeout;
    }

    /**
     * The budget for the upload leg.
     *
     * @return the configured budget for the presigned upload
     */
    public Duration uploadTimeout() {
        return uploadTimeout;
    }

    /**
     * The default polling budget.
     *
     * @return the budget used when {@link #waitForTerminal(String)} is called without one
     */
    public Duration waitTimeout() {
        return waitTimeout;
    }

    /**
     * The idle budget for {@link #streamText(String, Map, Consumer)}, or {@link Duration#ZERO}
     * when the idle timeout is disabled.
     *
     * @return the configured stream idle budget
     */
    public Duration streamIdleTimeout() {
        return streamIdleTimeout;
    }

    /**
     * How many times a retryable call is retried automatically.
     *
     * @return the configured retry count, between 0 and 5
     */
    public int maxRetries() {
        return maxRetries;
    }

    // Package-private accessor for tests verifying connection-pool reuse.
    HttpClient httpClient() {
        return http;
    }

    // ── Asset library ───────────────────────────────────────────────────

    /**
     * The asset library the key reaches: the personal library for a personal key, the team's
     * shared library for a team key.
     *
     * <p>Save files once and reference them as {@code sparkray://a/<id>} in any media field of model
     * inputs sent with keys of the same workspace, until they are deleted.
     *
     * @return this client's asset library namespace; the same instance on every call
     */
    public SparkRayAssets assets() {
        return assets;
    }

    /** Read the bare model list without downloading prices or schemas. */
    public ModelIdList listModelIds() {
        JsonNode list = exchange("GET", "/v1/models", null, Map.of(), true, requestTimeout, true, false);
        if (!list.path("data").isArray()) {
            throw new SparkRayProtocolException("the model list carried no data array", 200, null);
        }
        return toType(list, ModelIdList.class);
    }

    public AssetsUsage getAssetsUsage() {
        return call("GET", "/assets/usage", null, Map.of(), true, requestTimeout, AssetsUsage.class);
    }

    public AssetEntityPage listAssetEntities() {
        return listAssetEntities(null, null, null);
    }

    public AssetEntityPage listAssetEntities(String kind, String cursor, Integer limit) {
        StringBuilder query = new StringBuilder();
        Internal.appendParameter(query, "kind", kind);
        Internal.appendParameter(query, "cursor", cursor);
        Internal.appendParameter(query, "limit", limit == null ? null : limit.toString());
        String path = "/assets/entities" + (query.length() == 0 ? "" : "?" + query);
        return call("GET", path, null, Map.of(), true, requestTimeout, AssetEntityPage.class);
    }

    public AssetEntity getAssetEntity(String entityId) {
        String id = Internal.requireIdentifier(entityId, "entityId");
        if (id.equals(".") || id.equals("..")) {
            throw new IllegalArgumentException("invalid entityId");
        }
        String path = "/assets/entities/" + Internal.encodePathSegment(id);
        return call("GET", path, null, Map.of(), true, requestTimeout, AssetEntity.class);
    }

    public EnhancedPrompt enhancePrompt(String prompt) {
        return enhancePrompt(new EnhancePromptRequest(prompt, null, null, null), null);
    }

    public EnhancedPrompt enhancePrompt(EnhancePromptRequest request) {
        return enhancePrompt(request, null);
    }

    /**
     * Rewrites a prompt and waits for the result. <b>This is a paid call</b>, sent once.
     *
     * <p>A key that already produced a rewrite returns that one, {@link EnhancedPrompt#replayed()} and
     * at no extra cost, whatever the new prompt says: use a key for one request only. A rewrite that
     * fails is not charged, and its key stays used (409), so try again with a new one.
     *
     * <p>Every failure after the request was sent carries {@link SparkRayException#idempotencyKey()},
     * generated or not. When {@link SparkRayException#outcomeUnknown()} is true the rewrite may have
     * been charged; the identical request under that key then returns it. A 409 means it is still
     * running or failed without a charge.
     *
     * @param request        the prompt and its options
     * @param idempotencyKey at most 255 characters; {@code null} generates one
     * @return the rewritten prompt and what it cost
     * @throws NullPointerException     when {@code request} is null
     * @throws IllegalArgumentException when the key is malformed
     * @throws SparkRayException        when the service refuses or gives no usable answer
     */
    public EnhancedPrompt enhancePrompt(EnhancePromptRequest request, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        Map<String, String> idempotency = idempotencyHeaders(idempotencyKey);
        CreateOutcome outcome = new CreateOutcome(true);
        try {
            ExchangeResult result = exchangeWithHeaders("POST", "/prompts/enhance", request, idempotency, false,
                    enhanceTimeout, false, false, outcome);
            outcome.answered(200, null, result.headers());
            return toType(result.body(), EnhancedPrompt.class);
        } catch (SparkRayException failure) {
            throw failure.duringRewrite(idempotency.get("Idempotency-Key"), outcome.unknown);
        }
    }

    // ── Catalogue ───────────────────────────────────────────────────────

    /**
     * Lists every model callable with this API key, with this account's prices.
     *
     * <p>Free. Results are cached by the service for one minute.
     *
     * @return the catalogue
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public ModelPage listModels() {
        return listModels(ModelFilter.all());
    }

    /**
     * Lists the models matching a filter.
     *
     * <p>Free. This is the only source of callable model identifiers: models are added, renamed
     * behind a redirect and retired without any client release, so an identifier baked into a build
     * will eventually stop being the right one.
     *
     * @param filter the filter to apply; use {@link ModelFilter#all()} for none
     * @return the matching models
     * @throws NullPointerException    when {@code filter} is null
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public ModelPage listModels(ModelFilter filter) {
        Objects.requireNonNull(filter, "filter");
        return call("GET", "/models" + filter.toQuery(), null, Map.of(), true, requestTimeout, ModelPage.class);
    }

    /**
     * Fetches one model, including its input JSON Schema.
     *
     * <p>Free.
     *
     * @param model the exact identifier from the catalogue; it contains slashes and is sent as path
     *              segments, each one encoded on its own
     * @return the model
     * @throws IllegalArgumentException when {@code model} is blank, or has an empty, {@code .} or
     *                                  {@code ..} segment
     * @throws SparkRayException        with status 404 when no such model is visible to this key
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public ApiModel getModel(String model) {
        String path = "/models/" + Internal.encodePathSegments(model, "model");
        return call("GET", path, null, Map.of(), true, requestTimeout, ApiModel.class);
    }

    // ── Account ─────────────────────────────────────────────────────────

    /**
     * Reads the account's USD balance and the amount held by tasks that have not settled.
     *
     * <p>Free; needs the {@code read_balance} permission. Scoped to the account, not to this key:
     * every key on the account spends the same money.
     *
     * <p>Useful as a budget indicator and as the thing to alert on. It is <b>not</b> a way to
     * decide whether one request will be admitted: {@link #quote} prices one exact request and
     * reserves nothing.
     *
     * @return the current balance
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public Balance getBalance() {
        return call("GET", "/chat/credit", null, Map.of(), true, requestTimeout, Balance.class);
    }

    /**
     * Reads this API key's usage over the service's default period, the last 30 days ending today
     * (UTC).
     *
     * <p>Free; needs the {@code read_usage} permission. See
     * {@link #getUsage(LocalDate, LocalDate, String, TaskState, String)}.
     *
     * @return the usage report for the default period
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public UsageReport getUsage() {
        return getUsage(null, null, null, null, null);
    }

    /**
     * Reads this API key's usage over a range of UTC days.
     *
     * <p>Free; needs the {@code read_usage} permission. See
     * {@link #getUsage(LocalDate, LocalDate, String, TaskState, String)}.
     *
     * @param from first UTC day, inclusive; {@code null} for the service default
     * @param to   last UTC day, <b>inclusive</b>; {@code null} for the service default (today)
     * @return the usage report
     * @throws IllegalArgumentException when {@code to} is before {@code from}
     * @throws SparkRayException        when the service rejects the request, for example 400 for an
     *                                  invalid range
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UsageReport getUsage(LocalDate from, LocalDate to) {
        return getUsage(from, to, null, null, null);
    }

    /**
     * Reads this API key's usage, filtered ({@code GET /api/v1/usage}).
     *
     * <p>Free; needs the {@code read_usage} permission, and scoped to this key. Calls are
     * attributed to the day the task was created. {@link UsageReport#totalSpend()} sums settled
     * charges only; unsettled reservations are reported apart, so do not poll this to follow work
     * in flight: follow one task with {@link #waitForTerminal(String)}.
     *
     * @param from   first UTC day, inclusive; {@code null} for the service default, which is the
     *               last 30 days ending today
     * @param to     last UTC day, <b>inclusive</b>; {@code null} for the service default (today)
     * @param model  only tasks of this model; {@code null} for all
     * @param state  only tasks in this state; {@code null} for all
     * @param origin only tasks from this origin, as reported in {@link UsageReport#origins()};
     *               {@code null} for all
     * @return the usage report
     * @throws IllegalArgumentException when {@code to} is before {@code from}, {@code state} is
     *                                  {@link TaskState#UNKNOWN}, or {@code model} or
     *                                  {@code origin} is blank
     * @throws SparkRayException        when the service rejects the request, for example 400 for an
     *                                  invalid range or filter
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UsageReport getUsage(LocalDate from, LocalDate to, String model, TaskState state, String origin) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new IllegalArgumentException("to must not be before from");
        }
        if (state == TaskState.UNKNOWN) {
            throw new IllegalArgumentException("UNKNOWN is this client's fallback, not a state to filter on");
        }
        StringBuilder query = new StringBuilder();
        Internal.appendParameter(query, "from", from == null ? null : from.toString());
        Internal.appendParameter(query, "to", to == null ? null : to.toString());
        Internal.appendParameter(query, "model", model == null ? null : Internal.requireIdentifier(model, "model"));
        Internal.appendParameter(query, "state", state == null ? null : state.wireValue());
        Internal.appendParameter(query, "origin",
                origin == null ? null : Internal.requireIdentifier(origin, "origin"));
        String path = query.length() == 0 ? "/usage" : "/usage?" + query;
        return call("GET", path, null, Map.of(), true, requestTimeout, UsageReport.class);
    }

    // ── Task lifecycle ──────────────────────────────────────────────────

    /**
     * Lists this API key's most recent tasks ({@code GET /v1/tasks}), newest first.
     *
     * <p>Free. See {@link #listTasks(TaskFilter)}.
     *
     * @return the first page
     * @throws SparkRayException       when the service rejects the request
     * @throws SparkRayProtocolException  when the response is not the documented list
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public TaskPage listTasks() {
        return listTasks(TaskFilter.all());
    }

    /**
     * Lists the tasks matching a filter ({@code GET /v1/tasks}), newest first.
     *
     * <p>Free; needs the {@code read_tasks} permission. <b>The scope is this API key alone:</b>
     * tasks created by other keys are not listed. Page by repeating the filter with
     * {@link TaskFilter#withCursor(String)} set to {@link TaskPage#nextCursor()}, or let
     * {@link #listAllTasks(TaskFilter)} do it.
     *
     * @param filter the filter to apply; use {@link TaskFilter#all()} for none
     * @return the matching page
     * @throws NullPointerException    when {@code filter} is null
     * @throws SparkRayException       when the service rejects the request, for example 400 for an
     *                                 invalid filter or cursor
     * @throws SparkRayProtocolException  when the response is not the documented list
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public TaskPage listTasks(TaskFilter filter) {
        Objects.requireNonNull(filter, "filter");
        JsonNode list = exchange("GET", "/v1/tasks" + filter.toQuery(), null, Map.of(), true, requestTimeout,
                true, false);
        JsonNode data = list.get("data");
        if (data == null || !data.isArray()) {
            throw new SparkRayProtocolException("the task list carried no data array", 200, null);
        }
        ObjectNode shaped = mapper.createObjectNode();
        shaped.set("items", data);
        shaped.put("hasMore", list.path("has_more").asBoolean(false));
        String cursor = list.path("next_cursor").asText("");
        if (!cursor.isEmpty()) {
            shaped.put("nextCursor", cursor);
        }
        return toType(shaped, TaskPage.class);
    }

    /**
     * Walks every task matching a filter, page by page, newest first.
     *
     * <p>Free. Pages are fetched lazily as the iteration advances; a cursor that repeats ends the
     * walk with a {@link SparkRayProtocolException} instead of looping.
     *
     * @param filter the filter to apply; its cursor, if any, is where the walk starts
     * @return the matching tasks
     * @throws NullPointerException when {@code filter} is null
     */
    public Iterable<TaskSummary> listAllTasks(TaskFilter filter) {
        Objects.requireNonNull(filter, "filter");
        return new CursorWalk<>(filter.cursor(), cursor -> {
            TaskPage page = listTasks(filter.withCursor(cursor));
            return new CursorWalk.Page<>(page.items(), page.hasMore() ? page.nextCursor() : null);
        }, "task list");
    }

    /**
     * Prices one exact request without creating anything ({@code POST /api/v1/jobs/quote}).
     *
     * <p>Free and read-only: it reserves nothing and creates nothing. A quote is an estimate, not a
     * locked price. Only {@code model} and {@code input} are sent. Check the result with
     * {@link SpendGuard#check(TaskQuote, BigDecimal)} before a paid create.
     *
     * @param request the submission to price
     * @return the quote
     * @throws NullPointerException    when {@code request} is null
     * @throws SparkRayApiException    when the service refuses: 400 for the request's own
     *                                 parameters, 403 for a model this key may not use, 503
     *                                 ({@link SparkRayErrorKind#PRICING_UNAVAILABLE}) when pricing is
     *                                 temporarily unavailable
     * @throws SparkRayProtocolException  when the response is not the documented envelope
     * @throws SparkRayTransportException when no usable response is obtained
     */
    public TaskQuote quote(CreateTaskRequest request) {
        Objects.requireNonNull(request, "request");
        // Only what is priced. A webhook or a previous expectedCost has no bearing on the price,
        // and a quote exists precisely to discover the current one.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", request.model());
        body.put("input", request.input());
        return toType(exchange("POST", "/jobs/quote", body, Map.of(), true, requestTimeout, false, true),
                TaskQuote.class);
    }

    /**
     * Creates an asynchronous task ({@code POST /v1/tasks}).
     *
     * <p><b>This reserves funds.</b> Acceptance holds {@link AcceptedTask#estimatedCost()}; the
     * final charge is known once the task settles. Acceptance is not completion: wait with
     * {@link #waitForTerminal(String)}. Prefer {@link #run(CreateTaskRequest, BigDecimal)}, or
     * quote first and send {@link CreateTaskRequest#withExpectedCost(QuoteCheck)}, so that a price
     * that rose is refused rather than reserved.
     *
     * <p>Every create carries an {@code Idempotency-Key}. When {@code idempotencyKey} is null a
     * random UUID is generated for this call, and this client's own retries of the call (network
     * errors, 429, 5xx) reuse it, so a retry never creates a second task. Keep your own
     * key when you may resend after an uncertain outcome, for example across a restart: the same key
     * with the same request returns the original task, while the same key with a changed request is
     * refused with 409.
     *
     * <p>The time budget covers the retries too, so an attempt that uses all of it is not repeated.
     * Every failure after the request was sent carries {@link SparkRayException#idempotencyKey()},
     * generated or not, and {@link SparkRayException#outcomeUnknown()} tells whether the task may exist
     * anyway.
     *
     * @param request        the submission
     * @param idempotencyKey a stable key for this one logical submission, at most 255 characters;
     *                       {@code null} generates one
     * @return the accepted task
     * @throws NullPointerException     when {@code request} is null
     * @throws IllegalArgumentException when the key is blank, contains a line break or exceeds 255
     *                                  characters
     * @throws SparkRayApiException     when the service refuses; see {@link SparkRayException#kind()}
     *                                  ({@link SparkRayErrorKind#PRICE_CHANGED} for a price above
     *                                  {@code expectedCost}, {@link SparkRayErrorKind#INSUFFICIENT_BALANCE},
     *                                  {@link SparkRayErrorKind#CONCURRENCY_LIMIT} …)
     * @throws SparkRayProtocolException   when the response is not the documented object, or carries no
     *                                  task ID
     * @throws SparkRayTransportException  when no usable response is obtained after the retries; resend
     *                                  with the same key, or look the task up, never with a new key
     */
    public AcceptedTask createTask(CreateTaskRequest request, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        return submit("/v1/tasks", request, idempotencyHeaders(idempotencyKey), request.expectedCost(), true);
    }

    // One paid create. Every failure leaves here carrying its key and what the attempts say about
    // whether the task exists: a generated key that is not handed back turns a resend into a second
    // charge.
    private AcceptedTask submit(String path, Object body, Map<String, String> idempotency, BigDecimal expectedCost,
                                boolean unified) {
        CreateOutcome outcome = new CreateOutcome(false);
        try {
            ExchangeResult result = exchangeWithHeaders("POST", path, body, idempotency, true, createTimeout, unified,
                    false, outcome);
            outcome.answered(200, null, result.headers());
            AcceptedTask accepted = toType(result.body(), AcceptedTask.class);
            if (accepted.taskId() != null && !accepted.taskId().isBlank()) {
                return accepted;
            }
            if (outcome.taskId.isBlank()) {
                throw new SparkRayProtocolException("the create response carried no taskId", 200, null);
            }
            return new AcceptedTask(redact(outcome.taskId), accepted.state(), accepted.estimatedCost(),
                    accepted.sourceTaskId(), accepted.model(), accepted.createdAt(), accepted.pendingVerification());
        } catch (SparkRayException failure) {
            throw failure.duringCreate(idempotency.get("Idempotency-Key"), expectedCost,
                    redact(outcome.taskId).strip(), outcome.unknown);
        }
    }

    // What the attempts of one paid call leave behind.
    private static final class CreateOutcome {

        // Reasons of a 503 from a prompt rewrite that settle the matter: it failed and was not
        // charged, or was never started.
        private static final Set<String> REWRITE_NOT_CHARGED =
                Set.of("ENHANCEMENT_FAILED", "ENHANCEMENT_UNAVAILABLE");

        // The call is a prompt rewrite, which has no task header and its own rules.
        private final boolean rewrite;
        // Some attempt may have created the task without telling us.
        private boolean unknown;
        // Read from a success whose body could not be used.
        private String taskId = "";

        CreateOutcome(boolean rewrite) {
            this.rewrite = rewrite;
        }

        void unanswered() {
            unknown = true;
        }

        // An answer that did not yield a usable result; refusal is null for a success that could not
        // be read.
        void answered(int status, SparkRayApiException refusal, HttpHeaders headers) {
            int code = refusal == null ? 0 : refusal.businessCode();
            int verdict = status;
            if (status / 100 == 2 && code != 0) {
                // An envelope may report a refusal under HTTP 2xx; its code carries the class
                // (40201 -> 402).
                verdict = code;
                while (verdict >= 1000) {
                    verdict /= 10;
                }
            }
            if (rewrite) {
                if (refusal != null && refusal.reason().filter(REWRITE_NOT_CHARGED::contains).isPresent()) {
                    return;
                }
                // 409: an earlier request under this key has no result yet. It may still get one, and
                // be charged.
                unknown |= verdict / 100 == 2 || verdict == 408 || verdict == 409 || verdict >= 500;
            } else if (verdict / 100 == 2) {
                unknown = true;
                // Only on a success: the service names the task before it knows whether it will be
                // accepted, so a refusal can carry the ID of a task that was never charged.
                taskId = headers.firstValue("X-SparkRay-Task-Id").orElse("");
            } else if (verdict == 408 || verdict >= 500) {
                unknown = true;
            }
        }
    }

    /**
     * Fetches the current state of one task created by this API key ({@code GET /v1/tasks/{id}}).
     *
     * <p>Free. {@link TaskRecord#cost()} is the reservation until {@link TaskRecord#settled()},
     * then the final charge. {@link TaskRecord#reviewPending()} means the submission is being
     * verified: keep polling, never resubmit.
     *
     * @param taskId the task identifier
     * @return the task record
     * @throws IllegalArgumentException when {@code taskId} is blank
     * @throws SparkRayException        with status 404 when the task does not exist or was created by
     *                                  another key; the cases are deliberately indistinguishable
     * @throws SparkRayProtocolException   when the response is not the documented object
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public TaskRecord getTask(String taskId) {
        return getTask(taskId, requestTimeout);
    }

    /**
     * Creates a new paid task from a task's retained request ({@code POST /api/v1/jobs/retry}).
     *
     * <p><b>This reserves funds</b>, like {@link #createTask(CreateTaskRequest, String)}. The source
     * task is never modified, and price, permissions and balance are evaluated again. A failure
     * after the request was sent carries its key, as with {@code createTask}.
     *
     * @param taskId         the task to retry, created by this API key
     * @param idempotencyKey at most 255 characters; {@code null} generates one, reused for this
     *                       call's own retries
     * @return the new task, carrying {@link AcceptedTask#sourceTask()}
     * @throws IllegalArgumentException when {@code taskId} is blank or the key is malformed
     * @throws SparkRayApiException     409 with reason {@code RETRY_UNAVAILABLE} or
     *                                  {@code RETRY_IN_BATCH}, 404, 402 …
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public AcceptedTask retryTask(String taskId, String idempotencyKey) {
        return retryTask(taskId, idempotencyKey, null);
    }

    /**
     * Retries a task, refusing a reservation above {@code expectedCost}.
     *
     * @param taskId         the task to retry, created by this API key
     * @param idempotencyKey at most 255 characters; {@code null} generates one
     * @param expectedCost   a positive USD amount, or {@code null} for none; a higher reservation
     *                       is refused with 409 ({@link SparkRayErrorKind#PRICE_CHANGED})
     * @return the new task
     * @throws IllegalArgumentException when {@code taskId} is blank, the key is malformed or
     *                                  {@code expectedCost} is not positive
     * @throws SparkRayApiException     when the service refuses
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public AcceptedTask retryTask(String taskId, String idempotencyKey, BigDecimal expectedCost) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", Internal.requireText(taskId, "taskId"));
        if (expectedCost != null) {
            body.put("expectedCost", SpendGuard.requirePositive(expectedCost, "expectedCost").toPlainString());
        }
        return submit("/jobs/retry", body, idempotencyHeaders(idempotencyKey), expectedCost, false);
    }

    /**
     * Permanently removes a settled task's inputs and outputs ({@code DELETE /v1/tasks/{id}/content}).
     *
     * <p>Billing records stay, which is what {@link PurgeResult#billingRetained()} reports. This is
     * not a cancel; there is no cancel. Idempotent, so it is retried like a read. Needs the
     * {@code purge_tasks} permission.
     *
     * @param taskId the settled task whose content should be removed
     * @return what was removed
     * @throws IllegalArgumentException when {@code taskId} is blank
     * @throws SparkRayApiException     404 for an unknown task; 409 while the task is queued, running,
     *                                  being verified or not settled; 503 when temporarily unavailable
     * @throws SparkRayProtocolException   when the response is not the documented object
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public PurgeResult purgeTask(String taskId) {
        String path = taskPath(taskId) + "/content";
        return toType(exchange("DELETE", path, null, Map.of(), true, requestTimeout, true, false), PurgeResult.class);
    }

    /**
     * Polls until the task is terminal.
     *
     * <p>Bounded by the builder's wait timeout when one was set; otherwise by the task's
     * {@code deadlineAt} plus 60 seconds.
     *
     * @param taskId the task to poll
     * @return the terminal record, whatever the outcome; check {@link TaskRecord#succeeded()}
     * @throws IllegalArgumentException  when {@code taskId} is blank
     * @throws SparkRayWaitTimeoutException when the budget elapses first; it carries the task ID
     * @throws SparkRayException         when a poll is rejected for a reason that is not transient,
     *                                   or the task reports a state this release does not know
     */
    public TaskRecord waitForTerminal(String taskId) {
        return awaitTerminal(Internal.requireText(taskId, "taskId"), waitTimeoutConfigured ? waitTimeout : null,
                clock.instant());
    }

    /**
     * Polls until the task is terminal, bounded locally.
     *
     * <p>The interval starts at the configured initial value (2 seconds by default), grows by half
     * each round up to the configured ceiling (20 seconds by default), and carries jitter applied
     * after clamping. Each poll is a single HTTP attempt so transient errors never trigger nested
     * retry amplification; {@code Retry-After} (seconds or HTTP-date) on 429/503 and optional
     * {@code X-SparkRay-Poll-After-Ms} hints are honored inside the wait budget. Transient poll
     * failures (network, timeout, 429, 5xx) are retried inside the same budget. A task that is
     * {@link TaskRecord#reviewPending() being verified} is not finished and is polled on. A
     * succeeded record whose assets are still pending does not end the wait either.
     *
     * @param taskId  the task to poll
     * @param timeout the local budget
     * @return the terminal record, whatever the outcome
     * @throws IllegalArgumentException  when {@code taskId} is blank or {@code timeout} is not
     *                                   positive
     * @throws SparkRayWaitTimeoutException when the budget elapses. The task keeps running and is
     *                                   billed normally; resume polling with its ID, never resubmit
     * @throws SparkRayException         when a poll is rejected for a reason that is not transient,
     *                                   or the task reports a state this release does not know
     */
    public TaskRecord waitForTerminal(String taskId, Duration timeout) {
        String id = Internal.requireText(taskId, "taskId");
        return awaitTerminal(id, Internal.requirePositive(timeout, "timeout"), clock.instant());
    }

    private record PollResponse(TaskRecord task, Long pollAfterMillis) {
    }

    // budget null: the task's deadlineAt plus WAIT_GRACE once a record is read, DEFAULT_WAIT_TIMEOUT
    // from startedAt until then.
    private TaskRecord awaitTerminal(String id, Duration budget, Instant startedAt) {
        Instant deadline = startedAt.plus(budget == null ? DEFAULT_WAIT_TIMEOUT : budget);
        boolean fromRecord = budget == null;
        long initialMillis = initialPollInterval.toMillis();
        long intervalMillis = initialMillis;
        long ceilingMillis = maxPollInterval.toMillis();
        int consecutiveErrors = 0;
        TaskRecord last = null;

        while (clock.instant().isBefore(deadline)) {
            Duration remaining = Duration.between(clock.instant(), deadline);
            // Too little budget for a meaningful request: stop and throw the wait timeout, which
            // carries the task ID, rather than a request timeout, which does not.
            if (remaining.compareTo(MIN_POLL_BUDGET) < 0) {
                break;
            }
            PollResponse polled;
            Duration retryAfter = null;
            boolean failedAttempt = false;
            try {
                polled = pollTask(id, remaining.compareTo(requestTimeout) < 0 ? remaining : requestTimeout);
            } catch (SparkRayTransportException transientFailure) {
                // One failed poll is not the end of the wait: the task keeps running, so keep polling
                // while budget remains.
                polled = null;
                failedAttempt = true;
                consecutiveErrors++;
            } catch (SparkRayApiException rejected) {
                if (!rejected.transientFailure()) {
                    throw rejected;
                }
                polled = null;
                failedAttempt = true;
                consecutiveErrors++;
                retryAfter = rejected.retryAfter().orElse(null);
            } catch (SparkRayProtocolException malformed) {
                // A gateway or CDN HTML 429/502/503/504 page during polling is transient: keep
                // polling within the wait budget and honor Retry-After if present.
                if (!SparkRayApiException.RETRYABLE_HTTP_STATUS.contains(malformed.httpStatus())) {
                    throw malformed;
                }
                polled = null;
                failedAttempt = true;
                consecutiveErrors++;
                retryAfter = malformed.retryAfter().orElse(null);
            }
            Long pollAfterMillis = null;
            if (polled != null) {
                consecutiveErrors = 0;
                last = polled.task();
                pollAfterMillis = polled.pollAfterMillis();
                if (fromRecord && last.deadlineAt() != null) {
                    Instant byRecord = last.deadlineAt().plus(WAIT_GRACE);
                    Instant floor = clock.instant().plus(WAIT_GRACE);
                    deadline = byRecord.isAfter(floor) ? byRecord : floor;
                    fromRecord = false;
                }
                TaskState state = last.state();
                if (state == null || state == TaskState.UNKNOWN) {
                    // The state set is closed. A value outside it means this client is older than the
                    // server; polling on would only spin until the timeout.
                    throw new SparkRayApiException(
                            "task " + id + " reported a state this client release does not recognise", 200, 200, "", null);
                }
                if (state.terminal() && !hasPendingAssets(last)) {
                    return last;
                }
            }
            long delayMillis;
            if (failedAttempt) {
                long pollDelay = Internal.pollJitter(intervalMillis, random.getAsDouble());
                long errBase = Math.min(ceilingMillis, initialMillis << Math.min(consecutiveErrors, 10));
                if (errBase <= 0L) {
                    errBase = ceilingMillis;
                }
                long errDelay = Internal.pollJitter(errBase, random.getAsDouble());
                long retryAfterMillis = safeRetryAfterMillis(retryAfter) > 0L
                        ? Internal.positiveJitter(safeRetryAfterMillis(retryAfter), 0.25d, random.getAsDouble())
                        : 0L;
                delayMillis = Math.max(Math.max(pollDelay, errDelay), retryAfterMillis);
            } else if (!pollIntervalConfigured && pollAfterMillis != null) {
                delayMillis = Internal.positiveJitter(pollAfterMillis, 0.15d, random.getAsDouble());
            } else {
                delayMillis = Internal.pollJitter(intervalMillis, random.getAsDouble());
            }
            long remainingMillis = Math.max(0L, Duration.between(clock.instant(), deadline).toMillis());
            sleeper.accept(Math.min(delayMillis, remainingMillis));
            intervalMillis = Math.min(Math.round(intervalMillis * 1.5d), ceilingMillis);
        }
        throw new SparkRayWaitTimeoutException(id, Duration.between(startedAt, deadline), last);
    }

    /**
     * The guarded paid run: quote, check, create and wait.
     *
     * <ol>
     *   <li>Quotes the exact request (free). No usable price raises
     *       {@link SparkRaySpendGuardException} ({@link SparkRayErrorKind#QUOTE_UNUSABLE}); a failed
     *       quote raises its own error. Either way nothing is created.</li>
     *   <li>A worst case above {@code maxCostUsd} raises {@link SparkRaySpendGuardException}
     *       ({@link SparkRayErrorKind#BUDGET_EXCEEDED}); nothing is created.</li>
     *   <li>Creates the task with {@code expectedCost} = the quoted amount. A price that rose in
     *       between is refused by the service ({@link SparkRayErrorKind#PRICE_CHANGED}) and nothing
     *       is resubmitted.</li>
     *   <li>Waits, and returns the succeeded record. A task that ends {@code failed},
     *       {@code expired} or {@code canceled} raises {@link SparkRayTaskFailedException}; running
     *       out of time raises {@link SparkRayWaitTimeoutException} carrying the task ID.</li>
     * </ol>
     *
     * <p>Once the task is accepted, every failure carries {@link SparkRayException#taskId()}: a rejected
     * poll, an interrupted thread (whose interrupt flag stays set) and an unreadable record as well as
     * the two above. The task is billed normally, so read it with that ID and never call {@code run}
     * again for the same work. A failure of the create itself carries
     * {@link SparkRayException#idempotencyKey()} and {@link SparkRayException#outcomeUnknown()}.
     *
     * @param request    the submission
     * @param maxCostUsd the most this run may reserve, in USD; must be positive
     * @return the succeeded record
     * @throws NullPointerException        when {@code request} or {@code maxCostUsd} is null
     * @throws IllegalArgumentException    when {@code maxCostUsd} is not positive
     * @throws SparkRaySpendGuardException when the guard refuses the spend
     * @throws SparkRayTaskFailedException when the task does not succeed
     * @throws SparkRayWaitTimeoutException when the task is accepted but does not finish in time
     * @throws SparkRayException           when the quote, the create or a poll is rejected
     */
    public TaskRecord run(CreateTaskRequest request, BigDecimal maxCostUsd) {
        return run(request, maxCostUsd, null);
    }

    /**
     * The guarded paid run under a caller-chosen {@code Idempotency-Key}; see
     * {@link #run(CreateTaskRequest, BigDecimal)}.
     *
     * @param request        the submission
     * @param maxCostUsd     the most this run may reserve, in USD; must be positive
     * @param idempotencyKey at most 255 characters; {@code null} generates one
     * @return the succeeded record
     * @throws NullPointerException        when {@code request} or {@code maxCostUsd} is null
     * @throws IllegalArgumentException    when {@code maxCostUsd} is not positive or the key is malformed
     * @throws SparkRaySpendGuardException when the guard refuses the spend
     * @throws SparkRayTaskFailedException when the task does not succeed
     * @throws SparkRayWaitTimeoutException when the task is accepted but does not finish in time
     * @throws SparkRayException           when the quote, the create or a poll is rejected
     */
    public TaskRecord run(CreateTaskRequest request, BigDecimal maxCostUsd, String idempotencyKey) {
        Objects.requireNonNull(request, "request");
        BigDecimal ceiling = SpendGuard.requirePositive(maxCostUsd, "maxCostUsd");
        // Refuse a malformed key before the first request, not after the quote.
        Map<String, String> idempotency = idempotencyHeaders(idempotencyKey);
        Instant startedAt = clock.instant();
        // A failed quote (503 pricing unavailable, network, malformed) propagates: a guard that
        // cannot be evaluated blocks the spend.
        QuoteCheck check = SpendGuard.check(quote(request), ceiling);
        AcceptedTask accepted = createTask(request.withExpectedCost(check), idempotency.get("Idempotency-Key"));
        try {
            return awaitSuccess(accepted.taskId(), startedAt);
        } catch (SparkRayException failure) {
            throw failure.afterAcceptance(accepted.taskId(), idempotency.get("Idempotency-Key"));
        }
    }

    private TaskRecord awaitSuccess(String taskId, Instant startedAt) {
        TaskRecord done;
        if (waitTimeoutConfigured) {
            // Time spent quoting and creating comes out of the caller's budget.
            Duration remaining = waitTimeout.minus(Duration.between(startedAt, clock.instant()));
            if (remaining.compareTo(MIN_POLL_BUDGET) < 0) {
                throw new SparkRayWaitTimeoutException(taskId, waitTimeout, null);
            }
            done = awaitTerminal(taskId, remaining, clock.instant());
        } else {
            done = awaitTerminal(taskId, null, clock.instant());
        }
        if (!done.succeeded()) {
            throw new SparkRayTaskFailedException(done);
        }
        return done;
    }

    // ── Media ───────────────────────────────────────────────────────────

    /**
     * Step 1 of 3: asks for a presigned upload slot.
     *
     * <p>Free. Most callers want {@link #uploadBytes} or {@link #uploadFile(Path)}, which perform
     * all three steps; the steps are public for callers that stream bytes from elsewhere.
     *
     * @param contentType the media type of what is about to be sent
     * @param bytes       the exact byte count about to be sent; the commit compares it against what
     *                    actually arrived
     * @return the ticket
     * @throws NullPointerException     when {@code contentType} is null
     * @throws IllegalArgumentException when {@code bytes} is not positive or exceeds
     *                                  {@link #MAX_UPLOAD_BYTES}
     * @throws SparkRayException        with status 413 when the service refuses the declared size
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadTicket createUploadUrl(UploadContentType contentType, long bytes) {
        Objects.requireNonNull(contentType, "contentType");
        return createUploadUrl(contentType.mediaType(), bytes);
    }

    /**
     * Step 1 of 3, for any media type: asks for a presigned upload slot.
     *
     * <p>Free. The API contract takes the media type as a plain string and does not restrict it
     * here; whether a model accepts the file is decided when the task input is validated.
     *
     * @param contentType the media type of what is about to be sent, for example {@code image/png}
     * @param bytes       the exact byte count about to be sent; the commit compares it against what
     *                    actually arrived
     * @return the ticket
     * @throws IllegalArgumentException when {@code contentType} is blank or contains a line break,
     *                                  or {@code bytes} is not positive or exceeds
     *                                  {@link #MAX_UPLOAD_BYTES}
     * @throws SparkRayException        with status 413 when the service refuses the declared size
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadTicket createUploadUrl(String contentType, long bytes) {
        String mediaType = Internal.requireHeaderValue(contentType, "contentType");
        if (bytes <= 0) {
            throw new IllegalArgumentException("bytes must be positive");
        }
        if (bytes > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("uploads are limited to " + MAX_UPLOAD_BYTES + " bytes, and "
                    + bytes + " were declared");
        }
        Map<String, Object> body = Map.of("contentType", mediaType, "bytes", bytes);
        // No automatic retry: every call claims a fresh object key, so a retry would only leave
        // behind one more ticket nobody will ever use.
        return call("POST", "/common/upload-url", body, Map.of(), false, requestTimeout, UploadTicket.class);
    }

    /**
     * Step 2 of 3: moves the bytes to object storage.
     *
     * <p>Free, and it does not talk to the API at all. Two properties of this leg are easy to get
     * wrong and fail opaquely.
     *
     * <p>The ticket's headers are forwarded <b>unchanged</b>. They are part of what the presigned
     * URL signed, so dropping one, renaming one or helpfully adding one makes the signature stop
     * matching and storage answers 403.
     *
     * <p>No SparkRay {@code Authorization} header is attached. The URL is itself the grant and it
     * points at object storage rather than at the API; adding a key would only send the key
     * somewhere it was never needed.
     *
     * @param ticket the ticket obtained from {@link #createUploadUrl}
     * @param data   exactly the bytes declared when the ticket was created
     * @throws NullPointerException    when either argument is null
     * @throws SparkRayUploadException    when the data exceeds the ticket, or storage refuses the PUT
     * @throws SparkRayTimeoutException   when the upload budget elapses
     * @throws SparkRayTransportException when the transfer fails or the thread is interrupted
     */
    public void putUploadBytes(UploadTicket ticket, byte[] data) {
        Objects.requireNonNull(ticket, "ticket");
        Objects.requireNonNull(data, "data");
        putUpload(ticket, HttpRequest.BodyPublishers.ofByteArray(data), data.length);
    }

    // The PUT itself, for bytes in memory and for a file streamed from disk alike. The length is
    // checked against the ticket before anything is sent; the publisher sets Content-Length to it.
    private void putUpload(UploadTicket ticket, HttpRequest.BodyPublisher body, long length) {
        if (ticket.maxBytes() > 0 && length > ticket.maxBytes()) {
            throw new SparkRayUploadException(
                    "file is " + length + " bytes, above the ticket limit of " + ticket.maxBytes(), 413);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(ticket.uploadUrl()))
                .timeout(uploadTimeout);
        for (Map.Entry<String, String> header : ticket.headers().entrySet()) {
            // Content-Length is in that set, and the body publisher sets it to the real length —
            // the same number declared to the ticket — so skipping it does not change what
            // actually goes out.
            if (HEADERS_MANAGED_BY_THE_JDK.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                continue;
            }
            builder.header(header.getKey(), header.getValue());
        }
        HttpRequest put = builder
                .method(ticket.method(), body)
                .build();
        try {
            HttpResponse<Void> response = http.send(put, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 != 2) {
                throw new SparkRayUploadException(
                        "presigned upload failed with HTTP " + response.statusCode(), response.statusCode());
            }
        } catch (HttpTimeoutException timeout) {
            throw new SparkRayTimeoutException(uploadTimeout);
        } catch (IOException failure) {
            throw new SparkRayTransportException("presigned upload failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SparkRayTransportException("interrupted during the upload", interrupted);
        }
    }

    /**
     * Step 3 of 3: commits the upload, which is what makes the file usable.
     *
     * <p>Free. The service compares the stored size, media type and file signature against the
     * ticket, hashes the bytes and copies them to an immutable private key.
     *
     * @param fileId the identifier from {@link UploadTicket#fileId()}
     * @return the committed file, whose {@link UploadedFile#uri()} is what goes into task input
     * @throws IllegalArgumentException when {@code fileId} is blank
     * @throws SparkRayException        with status 409 when the stored bytes do not match the
     *                                  ticket (size or content type), which cannot be fixed by
     *                                  committing again: start over from a fresh ticket; 404 when
     *                                  the file is unknown or expired
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadedFile commitUploadedFile(String fileId) {
        String path = "/files/" + Internal.encodePathSegment(Internal.requireText(fileId, "fileId")) + "/commit";
        // The server explicitly guarantees commit is idempotent — repeating it returns the same
        // record — so a transport-level retry is safe here.
        return call("POST", path, null, Map.of(), true, requestTimeout, UploadedFile.class);
    }

    /**
     * Performs all three upload steps.
     *
     * <p>Free. Only needed for bytes held locally: a publicly reachable HTTPS URL can be placed in
     * model input directly, with no upload at all.
     *
     * @param data        the bytes to upload
     * @param contentType their media type
     * @return the committed file; place {@link UploadedFile#uri()} into the model input field
     * @throws NullPointerException     when either argument is null
     * @throws IllegalArgumentException when the data is empty or above {@link #MAX_UPLOAD_BYTES}
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket or the commit is rejected
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadedFile uploadBytes(byte[] data, UploadContentType contentType) {
        Objects.requireNonNull(contentType, "contentType");
        return uploadBytes(data, contentType.mediaType());
    }

    /**
     * Performs all three upload steps for any media type.
     *
     * <p>Free.
     *
     * @param data        the bytes to upload
     * @param contentType their media type, for example {@code image/png}
     * @return the committed file; place {@link UploadedFile#uri()} into the model input field
     * @throws NullPointerException     when {@code data} is null
     * @throws IllegalArgumentException when {@code contentType} is blank, or the data is empty or
     *                                  above {@link #MAX_UPLOAD_BYTES}
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket or the commit is rejected
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadedFile uploadBytes(byte[] data, String contentType) {
        Objects.requireNonNull(data, "data");
        UploadTicket ticket = createUploadUrl(contentType, data.length);
        putUploadBytes(ticket, data);
        return commitUploadedFile(ticket.fileId());
    }

    /**
     * Uploads a file, inferring the media type from its extension.
     *
     * <p>Free. The file is streamed from disk rather than read into memory. A large file on a slow
     * link may need a longer {@link Builder#uploadTimeout(Duration)} than the default.
     *
     * @param path the file to upload
     * @return the committed file
     * @throws NullPointerException     when {@code path} is null
     * @throws IllegalArgumentException when the extension maps to no {@link UploadContentType};
     *                                  pass the media type explicitly then
     * @throws IOException              when the file cannot be read
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket or the commit is rejected
     */
    public UploadedFile uploadFile(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        UploadContentType contentType = UploadContentType.fromFileName(path.getFileName().toString())
                .orElseThrow(() -> new IllegalArgumentException(
                        "cannot infer a media type from " + path.getFileName()
                                + "; pass an UploadContentType explicitly"));
        return uploadFile(path, contentType);
    }

    /**
     * Uploads a file with an explicit media type.
     *
     * <p>Free. The file is streamed from disk, not read into memory; see {@link #uploadFile(Path)}.
     *
     * @param path        the file to upload
     * @param contentType its media type, which the service verifies against the bytes
     * @return the committed file
     * @throws NullPointerException     when either argument is null
     * @throws IllegalArgumentException when the file is empty or above {@link #MAX_UPLOAD_BYTES}
     * @throws IOException              when the file cannot be read
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket or the commit is rejected
     */
    public UploadedFile uploadFile(Path path, UploadContentType contentType) throws IOException {
        Objects.requireNonNull(contentType, "contentType");
        return uploadFile(path, contentType.mediaType());
    }

    /**
     * Uploads a file with an explicit media type given as a string, for any type.
     *
     * <p>Free. The file is streamed from disk, not read into memory; see {@link #uploadFile(Path)}.
     *
     * @param path        the file to upload
     * @param contentType its media type, for example {@code image/png}
     * @return the committed file
     * @throws NullPointerException     when {@code path} is null
     * @throws IllegalArgumentException when {@code contentType} is blank, or the file is empty or
     *                                  above {@link #MAX_UPLOAD_BYTES}
     * @throws IOException              when the file cannot be read
     * @throws SparkRayUploadException     when storage refuses the transfer
     * @throws SparkRayException        when the ticket or the commit is rejected
     */
    public UploadedFile uploadFile(Path path, String contentType) throws IOException {
        Objects.requireNonNull(path, "path");
        long size = Files.size(path);
        // Open the file before asking for a ticket: a file that cannot be read should not leave a
        // claimed object key behind.
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.ofFile(path);
        UploadTicket ticket = createUploadUrl(contentType, size);
        putUpload(ticket, body, size);
        return commitUploadedFile(ticket.fileId());
    }

    /**
     * Imports a weights file from a public HTTPS URL ({@code POST /api/v1/files/import}).
     *
     * <p>Free; needs the {@code run_models} permission. See {@link #importFile(String, String)}.
     *
     * @param url a direct public HTTPS URL to a {@code .safetensors} file
     * @return the stored file, in the same shape as a committed upload
     * @throws IllegalArgumentException when {@code url} is blank
     * @throws SparkRayException        when the service refuses the import
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadedFile importFile(String url) {
        return importFile(url, null);
    }

    /**
     * Imports a weights file from a public HTTPS URL, with an access token for that one download
     * ({@code POST /api/v1/files/import}).
     *
     * <p>Free; needs the {@code run_models} permission. The service downloads the file once and
     * stores it as an upload of this account, so the result has the same shape as
     * {@link #commitUploadedFile(String)}: place {@link UploadedFile#uri()} in a model input, for
     * example {@code loras[].path}. Like an upload, the stored file is temporary.
     *
     * <p>{@code url} must be a direct HTTPS link to the file itself; a bare repository ID is not
     * accepted. {@code token} is accepted only when the URL's host is {@code huggingface.co}: the
     * service sends it as a Bearer header for this one download and never stores it, and refuses a
     * token for any other host with HTTP 400. This client never logs it.
     *
     * <p>The service answers only once the download is done, so the call is bounded by
     * {@link #uploadTimeout()} rather than the per-call request timeout. Not retried automatically:
     * each attempt is a fresh download.
     *
     * @param url   a direct public HTTPS URL to a {@code .safetensors} file
     * @param token an access token for that download, or {@code null} for none
     * @return the stored file, in the same shape as a committed upload
     * @throws IllegalArgumentException when {@code url} is blank, or {@code token} is blank rather
     *                                  than {@code null}
     * @throws SparkRayException        when the service refuses the import: 400 for an unsupported
     *                                  or private URL, a token for an unsupported host, or an
     *                                  incomplete file; 429 when imports are rate limited; 502 when
     *                                  the remote download fails
     * @throws SparkRayProtocolException   when the response is not the documented envelope
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public UploadedFile importFile(String url, String token) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", Internal.requireText(url, "url"));
        if (token != null) {
            body.put("token", Internal.requireText(token, "token"));
        }
        return call("POST", "/files/import", body, Map.of(), false, uploadTimeout, UploadedFile.class);
    }

    /**
     * Mints a fresh signed URL for the first output of a task.
     *
     * <p>Free.
     *
     * @param taskId the task that produced the output
     * @return the download ticket
     * @throws IllegalArgumentException when {@code taskId} is blank
     * @throws SparkRayException        with status 404 when the task is not visible to this key
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public DownloadTicket createDownloadUrl(String taskId) {
        return createDownloadUrl(taskId, null);
    }

    /**
     * Mints a fresh signed URL for one output of a task.
     *
     * <p>Free. Assets already arrive with usable URLs on the task record, so this exists to refresh
     * one that has expired, or to select a specific output by key.
     *
     * @param taskId the task that produced the output
     * @param key    the asset key from {@link TaskAsset#key()}, or {@code null} for the first output
     * @return the download ticket
     * @throws IllegalArgumentException when {@code taskId} is blank
     * @throws SparkRayException        with status 404 when the task or key is not visible to this
     *                                  key
     * @throws SparkRayTransportException  when no usable response is obtained
     */
    public DownloadTicket createDownloadUrl(String taskId, String key) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", Internal.requireText(taskId, "taskId"));
        if (key != null && !key.isBlank()) {
            body.put("key", key);
        }
        return call("POST", "/common/download-url", body, Map.of(), true, requestTimeout, DownloadTicket.class);
    }

    // ── Text stream ─────────────────────────────────────────────────────

    /**
     * Runs a text model and streams its answer ({@code POST /api/v1/jobs/stream}).
     *
     * <p><b>This is a paid request.</b> Needs the {@code run_models} permission. The response is
     * Server-Sent Events: chat-completion chunks as {@code data: {...}} lines, terminated by
     * {@code data: [DONE]}. Each non-empty {@code choices[0].delta.content} is handed to
     * {@code onText} as it arrives, and the whole text is returned once {@code [DONE]} is read.
     *
     * <p><b>Never retried automatically</b>, not even after a network error or a 5xx: a retry is a
     * second paid request. The status and content type are checked before anything is parsed:
     *
     * <ul>
     *   <li>A failure before the stream starts (a JSON error body with the real HTTP status, such as
     *       402, 403, 429, 502 or 503) is a {@link SparkRayApiException}.</li>
     *   <li>An {@code error} object inside a {@code data:} event raises
     *       {@link SparkRayStreamException} ({@link SparkRayErrorKind#STREAM_ERROR}).</li>
     *   <li>A stream that ends or breaks off without {@code [DONE]} raises
     *       {@link SparkRayStreamException} ({@link SparkRayErrorKind#STREAM_INTERRUPTED}).</li>
     * </ul>
     *
     * <p>Both stream failures carry the partial text and the task ID from
     * {@code X-SparkRay-Task-Id}. The request timeout bounds the wait for the response to start, not
     * the length of the stream. Each {@code data:} line is read as one event.
     *
     * @param model  a text model ID from the catalogue
     * @param input  chat-completion parameters, such as {@code messages} and {@code max_tokens}
     * @param onText receives each piece of text as it arrives; {@code null} to only collect it
     * @return the task ID and the complete text
     * @throws NullPointerException     when {@code input} is null
     * @throws IllegalArgumentException when {@code model} is blank
     * @throws SparkRayApiException     when the service refuses before the stream starts
     * @throws SparkRayStreamException  when the stream reports an error or ends without
     *                                  {@code [DONE]}
     * @throws SparkRayProtocolException  when the response is neither an event stream nor a JSON error
     * @throws SparkRayTransportException when no response is obtained
     */
    public StreamedText streamText(String model, Map<String, Object> input, Consumer<String> onText) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", Internal.requireText(model, "model"));
        body.put("input", Objects.requireNonNull(input, "input"));
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(baseUrl + "/jobs/stream"))
                .header("Accept", "text/event-stream")
                .header("Accept-Language", errorLanguage)
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", USER_AGENT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(serialize(body), StandardCharsets.UTF_8));
        if (!streamIdleTimeout.isZero()) {
            requestBuilder.timeout(streamIdleTimeout);
        }
        HttpRequest request = requestBuilder.build();

        HttpResponse<InputStream> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException timedOut) {
            throw new SparkRayTimeoutException(streamIdleTimeout);
        } catch (IOException failure) {
            throw new SparkRayTransportException("the stream request failed", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SparkRayTransportException("interrupted while awaiting the stream", interrupted);
        }

        int status = response.statusCode();
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        String taskId = response.headers().firstValue("X-SparkRay-Task-Id").orElse("");
        if (status != 200 || !contentType.toLowerCase(Locale.ROOT).startsWith("text/event-stream")) {
            String headerRequestId = response.headers().firstValue("X-SparkRay-Request-Id")
                    .orElse(response.headers().firstValue("X-Request-Id").orElse(""));
            byte[] raw;
            try (InputStream in = response.body()) {
                raw = in.readNBytes((int) MAX_RESPONSE_BYTES);
            } catch (IOException failure) {
                throw new SparkRayTransportException("the stream's error response could not be read", failure);
            }
            throw streamRefusal(status, redact(contentType), raw, headerRequestId, retryAfterOf(response));
        }

        StringBuilder text = new StringBuilder();
        boolean done = false;
        Duration idleBudget = streamIdleTimeout;
        boolean enforceIdleTimeout = !idleBudget.isZero();
        long idleMillis = enforceIdleTimeout ? Math.max(1L, idleBudget.toMillis()) : 0L;
        AtomicBoolean idleTimedOut = new AtomicBoolean(false);
        InputStream abortableBody = response.body();
        try (InputStream bodyStream = abortableBody) {
            BoundedLineReader reader = new BoundedLineReader(bodyStream, streamMaxLineBytes);
            while (true) {
                ScheduledFuture<?> idleGuard = (!enforceIdleTimeout || reader.hasBufferedLine()) ? null
                        : STREAM_IDLE_SCHEDULER.schedule(() -> {
                            idleTimedOut.set(true);
                            try {
                                abortableBody.close();
                            } catch (IOException ignored) {
                                // Best-effort abort of a stalled SSE read.
                            }
                        }, idleMillis, TimeUnit.MILLISECONDS);
                String line;
                try {
                    line = reader.readLine();
                } finally {
                    if (idleGuard != null) {
                        idleGuard.cancel(false);
                    }
                }
                if (idleTimedOut.get()) {
                    throw new SparkRayStreamException("the stream timed out while waiting for the next event",
                            SparkRayErrorKind.STREAM_INTERRUPTED, text.toString(), taskId,
                            new SparkRayTimeoutException(idleBudget));
                }
                if (line == null) {
                    break;
                }
                // Comments (":"), "event:", "id:" and blank separator lines carry no text.
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring("data:".length()).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if (data.equals("[DONE]")) {
                    done = true;
                    break;
                }
                JsonNode chunk;
                try {
                    chunk = mapper.readTree(data);
                } catch (JsonProcessingException malformed) {
                    throw new SparkRayStreamException("a stream event was not JSON", SparkRayErrorKind.STREAM_ERROR,
                            text.toString(), taskId, malformed);
                }
                if (chunk == null || !chunk.isObject()) {
                    throw new SparkRayStreamException("a stream event was not a JSON object",
                            SparkRayErrorKind.STREAM_ERROR, text.toString(), taskId, null);
                }
                JsonNode error = chunk.get("error");
                if (error != null && !error.isNull()) {
                    String message = error.isObject() ? error.path("message").asText("") : error.asText("");
                    throw new SparkRayStreamException(message.isEmpty() ? "the stream reported an error"
                            : "the stream reported an error: " + redact(message), SparkRayErrorKind.STREAM_ERROR,
                            text.toString(), taskId, null);
                }
                JsonNode content = chunk.path("choices").path(0).path("delta").path("content");
                if (content.isTextual() && !content.asText().isEmpty()) {
                    String piece = content.asText();
                    text.append(piece);
                    if (onText != null) {
                        onText.accept(piece);
                    }
                }
            }
        } catch (BoundedResponseBody.TooLarge tooLarge) {
            throw new SparkRayStreamException(
                    "a stream line exceeded the local " + streamMaxLineBytes + "-byte ceiling",
                    SparkRayErrorKind.STREAM_ERROR, text.toString(), taskId, tooLarge);
        } catch (IOException failure) {
            if (idleTimedOut.get()) {
                throw new SparkRayStreamException("the stream timed out while waiting for the next event",
                        SparkRayErrorKind.STREAM_INTERRUPTED, text.toString(), taskId,
                        new SparkRayTimeoutException(idleBudget));
            }
            throw new SparkRayStreamException("the stream broke off before [DONE]",
                    SparkRayErrorKind.STREAM_INTERRUPTED, text.toString(), taskId, failure);
        }
        if (!done) {
            throw new SparkRayStreamException("the stream ended without [DONE]", SparkRayErrorKind.STREAM_INTERRUPTED,
                    text.toString(), taskId, null);
        }
        return new StreamedText(taskId, text.toString());
    }

    // Reads UTF-8 lines from an SSE byte stream with a strict per-line byte ceiling so a malformed
    // or adversarial line without a newline cannot exhaust heap memory.
    private static final class BoundedLineReader {
        private final InputStream in;
        private final long maxLineBytes;
        private final byte[] buffer = new byte[8192];
        private int pos;
        private int limit;
        private boolean skipNextLf;

        BoundedLineReader(InputStream in, long maxLineBytes) {
            this.in = in;
            this.maxLineBytes = maxLineBytes;
        }

        boolean hasBufferedLine() {
            int scan = pos;
            if (skipNextLf && scan < limit && buffer[scan] == '\n') {
                scan++;
            }
            for (int i = scan; i < limit; i++) {
                byte b = buffer[i];
                if (b == '\n' || b == '\r') {
                    return true;
                }
            }
            return false;
        }

        String readLine() throws IOException {
            ByteArrayOutputStream line = null;
            long count = 0L;
            boolean sawAny = false;
            while (true) {
                if (pos >= limit) {
                    int read = in.read(buffer);
                    if (read == -1) {
                        if (!sawAny) {
                            return null;
                        }
                        return line == null ? "" : line.toString(StandardCharsets.UTF_8);
                    }
                    pos = 0;
                    limit = read;
                }
                if (skipNextLf) {
                    skipNextLf = false;
                    if (buffer[pos] == '\n') {
                        pos++;
                        continue;
                    }
                }
                int start = pos;
                while (pos < limit) {
                    byte b = buffer[pos];
                    if (b == '\n' || b == '\r') {
                        int len = pos - start;
                        count += len;
                        if (count > maxLineBytes) {
                            throw new BoundedResponseBody.TooLarge(maxLineBytes);
                        }
                        pos++;
                        if (b == '\r') {
                            if (pos < limit) {
                                if (buffer[pos] == '\n') {
                                    pos++;
                                }
                            } else {
                                skipNextLf = true;
                            }
                        }
                        if (line == null) {
                            return new String(buffer, start, len, StandardCharsets.UTF_8);
                        }
                        if (len > 0) {
                            line.write(buffer, start, len);
                        }
                        return line.toString(StandardCharsets.UTF_8);
                    }
                    pos++;
                }
                int len = pos - start;
                if (len > 0) {
                    sawAny = true;
                    count += len;
                    if (count > maxLineBytes) {
                        throw new BoundedResponseBody.TooLarge(maxLineBytes);
                    }
                    if (line == null) {
                        line = new ByteArrayOutputStream(Math.min(len * 2, 16384));
                    }
                    line.write(buffer, start, len);
                }
            }
        }
    }

    // A response that is not an event stream: the JSON error of a failure before the stream
    // started (envelope, or the unified error object), or something that is not the API at all.
    private SparkRayException streamRefusal(int status, String contentType, byte[] raw, String headerRequestId,
                                            Duration retryAfter) {
        JsonNode parsed;
        try {
            parsed = mapper.readTree(raw);
        } catch (IOException malformed) {
            parsed = null;
        }
        if (parsed == null || !parsed.isObject()) {
            return new SparkRayProtocolException("the stream answered HTTP " + status + " with "
                    + (contentType.isEmpty() ? "no content type" : contentType)
                    + " and a body that is not a JSON object", status, null);
        }
        JsonNode error = parsed.get("error");
        if (error != null && error.isObject()) {
            String message = error.path("message").asText("");
            return apiFailure(message.isEmpty() ? "the stream request failed with HTTP " + status : message,
                    status, 0, headerRequestId, retryAfter, null, textOrNull(error.get("type")),
                    textOrNull(error.get("code")), false);
        }
        int code = parsed.path("code").asInt(0);
        if (status / 100 == 2 && (code == 0 || code == 200)) {
            return new SparkRayProtocolException("the stream answered with "
                    + (contentType.isEmpty() ? "no content type" : contentType) + " instead of text/event-stream",
                    status, null);
        }
        String requestId = parsed.path("request_id").asText("");
        return apiFailure(parsed.path("msg").asText("the stream request failed with HTTP " + status),
                status, code, requestId.isEmpty() ? headerRequestId : requestId, retryAfter,
                failureReason(parsed.get("data")), null, null, false);
    }

    // ── Request pipeline ────────────────────────────────────────────────

    private TaskRecord getTask(String taskId, Duration timeout) {
        return toType(exchange("GET", taskPath(taskId), null, Map.of(), true, timeout, true, false), TaskRecord.class);
    }

    // Single-attempt read inside waitForTerminal (no inner retry amplification) with poll-hint parsing.
    private PollResponse pollTask(String taskId, Duration timeout) {
        ExchangeResult result = exchangeWithHeaders("GET", taskPath(taskId), null, Map.of(), false, timeout, true, false,
                new CreateOutcome(false));
        TaskRecord task = toType(result.body(), TaskRecord.class);
        Long pollAfterMillis = parsePollAfterMillis(result.headers());
        return new PollResponse(task, pollAfterMillis);
    }

    private record ExchangeResult(JsonNode body, HttpHeaders headers) {
    }

    private static Long parsePollAfterMillis(HttpHeaders headers) {
        Optional<String> header = headers.firstValue("x-sparkray-poll-after-ms");
        if (header.isEmpty()) {
            return null;
        }
        String value = header.get().trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            double ms = Double.parseDouble(value);
            if (!Double.isFinite(ms) || ms <= 0.0d) {
                return null;
            }
            if (ms <= MIN_POLL_AFTER_HINT_MILLIS) {
                return MIN_POLL_AFTER_HINT_MILLIS;
            }
            if (ms >= MAX_POLL_AFTER_HINT_MILLIS) {
                return MAX_POLL_AFTER_HINT_MILLIS;
            }
            return Math.round(ms);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static String taskPath(String taskId) {
        return "/v1/tasks/" + Internal.encodePathSegment(Internal.requireText(taskId, "taskId"));
    }

    // Package-private so the asset namespaces share this one request pipeline: the same retries,
    // envelope checks and error mapping, rather than a second copy that drifts.
    <T> T call(String method, String path, Object body, Map<String, String> headers, boolean retryable,
               Duration timeout, Class<T> type) {
        return toType(exchange(method, path, body, headers, retryable, timeout, false, false), type);
    }

    private <T> T toType(JsonNode data, Class<T> type) {
        try {
            return mapper.treeToValue(data, type);
        } catch (JsonProcessingException | IllegalArgumentException failure) {
            // Jackson reports an IOException from a deserializer, here an unreadable timestamp, as an
            // IllegalArgumentException.
            throw new SparkRayProtocolException(
                    "the response payload did not match " + type.getSimpleName(), 200, failure);
        }
    }

    private JsonNode exchange(String method, String path, Object body, Map<String, String> extraHeaders,
                              boolean retryable, Duration timeout, boolean unified, boolean pricing) {
        return exchangeWithHeaders(method, path, body, extraHeaders, retryable, timeout, unified, pricing,
                new CreateOutcome(false)).body();
    }

    // One request with bounded retries. unified: the path is under the root (/v1/...), success is a
    // bare JSON object and a failure is {"error":{message,type,code}}; otherwise the path is under
    // the base URL (/api/v1/...) and both success and failure are the {code,msg,data,request_id}
    // envelope, whose data is returned. pricing: the request is a quote, where a 503 means pricing
    // is unavailable. outcome: told about every attempt that was not a usable success; only a paid
    // call reads it.
    private ExchangeResult exchangeWithHeaders(String method, String path, Object body, Map<String, String> extraHeaders,
                                               boolean retryable, Duration timeout, boolean unified, boolean pricing,
                                               CreateOutcome outcome) {
        String payload = serialize(body);
        Instant deadline = clock.instant().plus(timeout);
        SparkRayException lastFailure = null;

        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            Duration remaining = Duration.between(clock.instant(), deadline);
            if (remaining.isNegative() || remaining.isZero()) {
                throw lastFailure == null ? new SparkRayTimeoutException(timeout) : lastFailure;
            }

            HttpResponse<String> response;
            try {
                response = http.send(buildRequest(method, (unified ? rootUrl : baseUrl) + path, payload,
                        extraHeaders, remaining), BoundedResponseBody.handler(MAX_RESPONSE_BYTES));
            } catch (HttpTimeoutException timedOut) {
                outcome.unanswered();
                lastFailure = new SparkRayTimeoutException(timeout);
                if (!retryable || attempt == maxRetries) {
                    throw lastFailure;
                }
                logRetry(method, path, "a local timeout", attempt);
                backOff(attempt, null, deadline);
                continue;
            } catch (IOException failure) {
                outcome.unanswered();
                if (BoundedResponseBody.tooLarge(failure)) {
                    // Do not retry. This is not turbulence: the same broken intermediary will
                    // emit exactly the same thing again.
                    throw new SparkRayTransportException("the API response exceeded the local "
                            + MAX_RESPONSE_BYTES + "-byte ceiling; something between this client and the API"
                            + " is not answering with the API's own response", failure);
                }
                lastFailure = new SparkRayTransportException("the network request failed", failure);
                if (!retryable || attempt == maxRetries) {
                    throw lastFailure;
                }
                logRetry(method, path, "a transport failure", attempt);
                backOff(attempt, null, deadline);
                continue;
            } catch (InterruptedException interrupted) {
                // Restore the interrupt flag, or cancellation logic further up never sees it.
                Thread.currentThread().interrupt();
                outcome.unanswered();
                throw new SparkRayTransportException("interrupted while awaiting the API response", interrupted);
            }

            int status = response.statusCode();
            Duration responseRetryAfter = retryAfterOf(response);
            JsonNode parsed;
            SparkRayProtocolException unreadable = null;
            try {
                parsed = mapper.readTree(response.body());
                if (parsed == null || !parsed.isObject()) {
                    unreadable = new SparkRayProtocolException(unified ? "the response body was not a JSON object"
                            : "the response body was not the documented {code,msg,data,request_id} envelope",
                            status, null, responseRetryAfter);
                }
            } catch (JsonProcessingException malformed) {
                parsed = null;
                unreadable = new SparkRayProtocolException("the response body was not JSON", status, malformed,
                        responseRetryAfter);
            }
            if (unreadable != null) {
                outcome.answered(status, null, response.headers());
                // An empty or unreadable body behind a 429 / 5xx is an ambiguous outcome: retry it
                // like the status alone (a create carries its key, so a retry cannot duplicate it).
                if (retryable && attempt < maxRetries
                        && SparkRayApiException.RETRYABLE_HTTP_STATUS.contains(status)) {
                    lastFailure = unreadable;
                    if (backOff(attempt, responseRetryAfter, deadline)) {
                        logRetry(method, path, "an unreadable body behind HTTP " + status, attempt);
                        continue;
                    }
                }
                throw unreadable;
            }

            String headerRequestId = response.headers().firstValue("X-SparkRay-Request-Id")
                    .orElse(response.headers().firstValue("X-Request-Id").orElse(""));
            SparkRayApiException failure;
            if (unified) {
                if (status / 100 == 2) {
                    return new ExchangeResult(parsed, response.headers());
                }
                JsonNode error = parsed.path("error");
                if (!error.isObject() && parsed.path("code").isInt()) {
                    // GET /v1/tasks answers an invalid filter or cursor from the shared filter
                    // parser, in the envelope dialect (code, msg, data.reason, request_id).
                    int code = parsed.path("code").asInt(0);
                    String requestId = parsed.path("request_id").asText("");
                    failure = apiFailure(parsed.path("msg").asText("the request failed with HTTP " + status),
                            status, code, requestId.isEmpty() ? headerRequestId : requestId, responseRetryAfter,
                            failureReason(parsed.get("data")), null, null, pricing);
                } else {
                    String message = error.path("message").asText("");
                    failure = apiFailure(
                            message.isEmpty() ? "the request failed with HTTP " + status : message, status, 0,
                            headerRequestId, responseRetryAfter, null, textOrNull(error.get("type")),
                            textOrNull(error.get("code")), pricing);
                }
            } else {
                int code = parsed.path("code").asInt(0);
                String requestId = parsed.path("request_id").asText("");
                if (status / 100 == 2 && code == 200) {
                    JsonNode data = parsed.get("data");
                    if (data == null || data.isNull()) {
                        outcome.answered(status, null, response.headers());
                        throw new SparkRayProtocolException("a successful envelope carried no data", status, null);
                    }
                    return new ExchangeResult(data, response.headers());
                }
                String message = parsed.path("msg").asText("the request failed with HTTP " + status);
                failure = apiFailure(message, status, code,
                        requestId.isEmpty() ? headerRequestId : requestId, responseRetryAfter,
                        failureReason(parsed.get("data")), null, null, pricing);
            }
            outcome.answered(status, failure, response.headers());
            Duration retryAfter = failure.retryAfter().orElse(null);
            if (retryable && attempt < maxRetries && failure.transientFailure()) {
                lastFailure = failure;
                if (backOff(attempt, retryAfter, deadline)) {
                    logRetry(method, path, "HTTP " + status, attempt);
                    continue;
                }
            }
            throw failure;
        }
        throw lastFailure == null
                ? new SparkRayTransportException("the request produced no response")
                : lastFailure;
    }

    // A server can echo the Authorization header in any field included in describe().
    private SparkRayApiException apiFailure(String message, int status, int code, String requestId,
                                           Duration retryAfter, String reason, String type, String errorCode,
                                           boolean pricing) {
        return new SparkRayApiException(redact(message), status, code, redact(requestId), retryAfter,
                redact(reason), redact(type), redact(errorCode), pricing);
    }

    private String redact(String text) {
        return text == null ? null : text.replace(apiKey, "[redacted]");
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isEmpty() ? node.asText() : null;
    }

    private HttpRequest buildRequest(String method, String url, String payload, Map<String, String> extraHeaders,
                                     Duration remaining) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(remaining)
                .header("Accept", "application/json")
                .header("Accept-Language", errorLanguage)
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", USER_AGENT);
        if (payload != null) {
            builder.header("Content-Type", "application/json");
        }
        extraHeaders.forEach(builder::header);
        return builder
                .method(method, payload == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
    }

    private String serialize(Object body) {
        if (body == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("the request body could not be serialized to JSON", failure);
        }
    }

    // Method, path and reason only. Never the key, the request body, the response body or any
    // signed URL — a published library that writes those into its users' logs has created a leak
    // on their behalf.
    private void logRetry(String method, String path, String reason, int attempt) {
        LOG.log(System.Logger.Level.DEBUG, () -> "retrying " + method + " " + path + " after " + reason
                + " (attempt " + (attempt + 1) + " of " + (maxRetries + 1) + ")");
    }

    private Duration retryAfterOf(HttpResponse<?> response) {
        Optional<String> header = response.headers().firstValue("retry-after");
        if (header.isEmpty()) {
            return null;
        }
        String value = header.get().trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(value);
            if (seconds <= 0L) {
                return Duration.ZERO;
            }
            return Duration.ofSeconds(Math.min(seconds, MAX_PARSED_RETRY_AFTER_SECONDS));
        } catch (NumberFormatException notInteger) {
            try {
                double seconds = Double.parseDouble(value);
                if (Double.isFinite(seconds)) {
                    if (seconds <= 0.0d) {
                        return Duration.ZERO;
                    }
                    if (seconds >= MAX_PARSED_RETRY_AFTER_SECONDS) {
                        return MAX_PARSED_RETRY_AFTER;
                    }
                    return Duration.ofMillis(Math.round(seconds * 1000.0d));
                }
            } catch (NumberFormatException notDecimal) {
                // Fall through to HTTP-date parsing.
            }
            // Retry-After may also be an HTTP date; both forms are valid.
            try {
                Duration delay = Duration.between(clock.instant(),
                        Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value)));
                if (delay.isNegative()) {
                    return Duration.ZERO;
                }
                return delay.compareTo(MAX_PARSED_RETRY_AFTER) > 0 ? MAX_PARSED_RETRY_AFTER : delay;
            } catch (DateTimeException notADate) {
                return null;
            }
        }
    }

    private static long safeRetryAfterMillis(Duration retryAfter) {
        if (retryAfter == null || retryAfter.isZero() || retryAfter.isNegative()) {
            return 0L;
        }
        Duration clamped = retryAfter.compareTo(MAX_PARSED_RETRY_AFTER) > 0 ? MAX_PARSED_RETRY_AFTER : retryAfter;
        return clamped.toMillis();
    }

    // A failure envelope may carry data: {"reason": "<code>"}. Any non-empty string is passed
    // through verbatim, so a reason the service adds later still reaches the caller; anything that
    // is not a string is treated as no reason at all.
    private static String failureReason(JsonNode data) {
        if (data == null || !data.isObject()) {
            return null;
        }
        JsonNode reason = data.get("reason");
        return reason != null && reason.isTextual() && !reason.asText().isEmpty() ? reason.asText() : null;
    }

    // False means return the original refusal, including its Retry-After, instead of
    // consuming the request budget. Apply the same policy to JSON and gateway errors.
    private boolean backOff(int attempt, Duration retryAfter, Instant deadline) {
        long exponential = Math.min(retryBaseDelay.toMillis() << Math.min(attempt, 16), maxRetryDelay.toMillis());
        // The server's own delay wins with +0..25% positive jitter so synchronized clients do not
        // wake in lockstep.
        long baseRetryAfterMillis = safeRetryAfterMillis(retryAfter);
        long retryAfterMillis = baseRetryAfterMillis > 0L
                ? Internal.positiveJitter(baseRetryAfterMillis, 0.25d, random.getAsDouble())
                : 0L;
        long delay = Math.max(Internal.jitter(exponential, random.getAsDouble()), retryAfterMillis);
        long remaining = Duration.between(clock.instant(), deadline).toMillis();
        if (baseRetryAfterMillis > 0L && (delay >= remaining || delay > MAX_RETRY_AFTER.toMillis())) {
            return false;
        }
        sleeper.accept(Math.min(delay, Math.max(0L, remaining)));
        return true;
    }

    private static boolean hasPendingAssets(TaskRecord task) {
        if (task.state() != TaskState.SUCCEEDED) {
            return false;
        }
        for (TaskAsset asset : task.assets()) {
            if (asset.pending() && !asset.unavailable()) {
                return true;
            }
        }
        return false;
    }

    // Every create and retry carries a key. One generated here belongs to this one logical call and
    // is reused by every retry exchange() makes of it, so a retry can never become a second task.
    private static Map<String, String> idempotencyHeaders(String idempotencyKey) {
        String key = idempotencyKey == null ? UUID.randomUUID().toString() : requireIdempotencyKey(idempotencyKey);
        return Map.of("Idempotency-Key", key);
    }

    static String requireIdempotencyKey(String idempotencyKey) {
        String value = Internal.requireHeaderValue(idempotencyKey, "idempotencyKey");
        if (value.length() > 255) {
            throw new IllegalArgumentException("idempotencyKey must be at most 255 characters");
        }
        return value;
    }
}
