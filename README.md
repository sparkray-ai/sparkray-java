<div align="center">

# sparkray-java

**Java SDK for [SparkRay](https://sparkray.ai)** — image, video and audio generation tasks, priced
before you spend.

[Get a key](https://sparkray.ai) · [Models](https://sparkray.ai/models) · [Docs](https://sparkray.ai/docs) · [Status](https://status.sparkray.ai)

</div>

---

SparkRay bills in USD, pay as you go. Media generation is asynchronous: you quote a request (free),
create a task (paid; the quoted amount is reserved), and wait for the result. This package covers that
lifecycle plus uploads, the asset library, balance, usage and webhook verification. Requires
**Java 17+**. The only runtime dependency is Jackson 2.x. CI also verifies compatibility with
`jackson-databind` 2.12 for applications that manage their own version.

## Install

Add the Maven Central dependency to your `pom.xml`.

```xml
<dependency>
  <groupId>ai.sparkray</groupId>
  <artifactId>sparkray-java</artifactId>
  <version>0.2.1</version>
</dependency>
```

With Gradle, use `mavenCentral()` and add the following dependency.

```kotlin
implementation("ai.sparkray:sparkray-java:0.2.1")
```

## Quickstart

Set `SPARKRAY_API_KEY` (keys start with `sk-sr-`). The example below runs as written: steps 1 and 2
are free, and step 3, the paid one, runs only when you also set `SPARKRAY_RUN_PAID=1`. Replace
`MODEL_ID_FROM_CATALOG` with an ID printed by step 1.

```java
import ai.sparkray.*;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

public class Quickstart {
    public static void main(String[] args) throws Exception {
        SparkRayClient client = SparkRayClient.builder().apiKeyFromEnvironment().build();

        // 1. Free, read-only connectivity check: the model catalog.
        for (ApiModel model : client.listModels().items()) {
            System.out.println(model.model());
        }

        // 2. Free quote: reserves nothing, creates nothing.
        CreateTaskRequest request = CreateTaskRequest.of(
                "MODEL_ID_FROM_CATALOG", Map.of("prompt", "a paper lantern in fog"));
        TaskQuote quote = client.quote(request);
        QuoteCheck check = SpendGuard.check(quote, new BigDecimal("0.50"));   // fails closed
        System.out.println("would reserve " + quote.amountUsd() + " USD, worst case "
                + check.worstCaseUsd().toPlainString() + " USD");

        // 3. Paid, and only on explicit opt-in.
        if (!"1".equals(System.getenv("SPARKRAY_RUN_PAID"))) {
            return;
        }
        TaskRecord task = client.run(request, new BigDecimal("0.50"));

        // 4. The result: the task's asset list. Signed URLs are short-lived — download now, never store or log them.
        int n = 0;
        for (TaskAsset asset : task.assets()) {
            String url = asset.url().orElseThrow();
            try (InputStream in = URI.create(url).toURL().openStream()) {
                Files.copy(in, Path.of("output-" + (++n)), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        task.outputText().ifPresent(System.out::println);   // some models answer in text instead
    }
}
```

`run` is the guarded path: it quotes, refuses a missing or unusable price, refuses a worst case
above your ceiling, creates the task with `expectedCost` set to the quoted amount (so a price that
rose in between is refused by the service instead of reserved), and waits. The same steps by hand:

```java
TaskQuote quote = client.quote(request);
QuoteCheck check = SpendGuard.check(quote, new BigDecimal("0.50"));
AcceptedTask accepted = client.createTask(request.withExpectedCost(check), null);   // paid
TaskRecord task = client.waitForTerminal(accepted.taskId());
```

A quote is an estimate, not a locked price. `AcceptedTask.estimatedCost()` is the amount reserved;
`TaskRecord.cost()` is still the reservation while `settled()` is false and the final charge once
it is true.

## Tasks

| Call | Endpoint | Cost |
| --- | --- | --- |
| `client.quote(request)` | `POST /api/v1/jobs/quote` | free |
| `client.createTask(request, idempotencyKey)` | `POST /v1/tasks` | paid |
| `client.run(request, maxCostUsd)` | quote, check, create, wait | paid |
| `client.getTask(taskId)` / `waitForTerminal(taskId)` | `GET /v1/tasks/{id}` | free |
| `client.listTasks(filter)` / `listAllTasks(filter)` | `GET /v1/tasks` (cursor pages) | free |
| `client.purgeTask(taskId)` | `DELETE /v1/tasks/{id}/content` | free |
| `client.retryTask(taskId, idempotencyKey)` | `POST /api/v1/jobs/retry` | paid |

- A key only sees the tasks it created; another key's task ID answers 404.
- `TaskRecord.reviewPending()` means the submission is being verified. The task exists and it is
  not a failure: keep the ID, keep polling, never resubmit.
- `waitForTerminal` polls every 2 s, backing off to 5 s, retries transient poll failures, and by
  default waits until the task's `deadlineAt` plus 60 s. On timeout it throws
  `SparkRayWaitTimeoutException` with `taskId()`: the task keeps running and is billed normally, so
  resume polling rather than resubmitting.
- `purgeTask` removes a settled task's inputs and outputs permanently; billing records stay. There
  is no cancel.
- `listAllTasks` walks the cursor pages for you; with `listTasks`, pass `page.nextCursor()` back via
  `filter.withCursor(...)` and keep the rest of the filter unchanged.

## Errors and retries

Every failure is a `SparkRayException`, and `kind()` names it the same way whichever response
dialect reported it (the job surface's numeric envelope codes, or the `/v1` surface's
`{"error":{...}}`). `SparkRayApiException` also exposes `httpStatus()`, `businessCode()`,
`errorType()`, `errorCode()`, `reason()`, `requestId()` (quote it to support) and `retryAfter()`.

```java
try {
    client.run(request, new BigDecimal("0.50"));
} catch (SparkRaySpendGuardException refused) {
    // QUOTE_UNUSABLE or BUDGET_EXCEEDED: nothing was created.
} catch (SparkRayWaitTimeoutException late) {
    // Still running and billed: resume with client.waitForTerminal(late.taskId()).
} catch (SparkRayException failure) {
    if (!failure.taskId().isEmpty()) {
        // The task exists and is billed: read it with client.waitForTerminal(failure.taskId()).
    } else if (failure.outcomeUnknown()) {
        // It may exist. Send the same request again with the same expectedCost and key:
        // client.createTask(request.withExpectedCost(failure.expectedCost().get()), failure.idempotencyKey())
        // returns the original task instead of a second one.
    }
    switch (failure.kind()) {
        case PRICE_CHANGED -> System.out.println("price rose; quote again and review it");
        case INSUFFICIENT_BALANCE -> System.out.println("add funds");
        case PERMISSION -> System.out.println("this key lacks the permission for this call");
        case EMAIL_NOT_VERIFIED -> System.out.println("verify the account's email address");
        default -> throw failure;
    }
}
```

| `kind()` | Meaning |
| --- | --- |
| `AUTHENTICATION` | Missing, unknown, revoked or expired key (401) |
| `PERMISSION`, `MODEL_NOT_ALLOWED`, `IP_NOT_ALLOWED` | The key may not do this (403); adding funds does not help |
| `MODEL_UNAVAILABLE`, `EMAIL_NOT_VERIFIED` | The account may not do this (403); changing the key does not help |
| `INSUFFICIENT_BALANCE`, `SPEND_CAP_EXCEEDED`, `BILLING` | 402 |
| `PRICE_CHANGED` | The reservation would exceed `expectedCost` (409); nothing was created |
| `IDEMPOTENCY_CONFLICT`, `CONFLICT` | Same key with a different request, or another 409 |
| `RATE_LIMIT` | 429, retried automatically |
| `CONCURRENCY_LIMIT` | Too many active tasks (429); surfaced at once, clears when a task finishes |
| `NOT_FOUND`, `GONE`, `INVALID_REQUEST` | 404, 410, 400 / 413 |
| `PRICING_UNAVAILABLE`, `SERVER` | 503 on a quote or create; other 5xx |
| `QUOTE_UNUSABLE`, `BUDGET_EXCEEDED` | Raised locally by the spend guard |
| `WAIT_TIMEOUT`, `TASK_FAILED` | The wait ran out (carries the task ID); the task ended failed / expired / canceled |
| `STREAM_ERROR`, `STREAM_INTERRUPTED` | A text stream failed after it started; `partialText()` and `taskId()` are kept |
| `WEBHOOK_VERIFICATION`, `TRANSPORT`, `TIMEOUT`, `PROTOCOL`, `UPLOAD` | Local failures |

**Idempotency.** Every create and retry carries an `Idempotency-Key`. Pass `null` and a UUID is
generated for that call and reused for each of its automatic retries, so a retry never creates a
second task. When the call fails anyway, `failure.idempotencyKey()` hands that key back, and
`failure.outcomeUnknown()` says whether the task may exist. Keep your own key when you might resend
after a restart: the same key with the same request returns the original task; the same key with a
changed request is refused with 409, and a changed request needs a new key.

**Time budget.** One call gets 30 seconds, retries included, and a create gets 40
(`DEFAULT_CREATE_TIMEOUT`), a prompt rewrite 50; `requestTimeout(...)` on the builder replaces them all. An attempt that uses the
whole budget is not repeated: the call ends in a `TIMEOUT`, with `outcomeUnknown()` true for a create.

**Automatic retries** (2 by default, exponential backoff with jitter from 0.5 s up to 8 s):
reads, quotes, purges and keyed creates are retried within that budget on network errors, 429 and
500 / 502 / 503 / 504. `Retry-After` is honoured when present; one longer than 60 s is returned to
you as the error instead of slept through. 400, 401, 402, 403, 404 and 409 are never retried.
Streams and file imports are never retried automatically.

## Webhooks

Pass a public HTTPS URL with `request.withCallBackUrl(url)` (sent as `webhookUrl`). Deliveries carry
`X-SparkRay-Event`, `X-SparkRay-Delivery`, `X-SparkRay-Timestamp` and
`X-SparkRay-Signature: v1=<hex>` (plus `X-SparkRay-Previous-Signature` during a secret rotation).
Events are `task.succeeded`, `task.failed` (read the state: failed, expired or canceled) and
`webhook.test`.

```java
CallbackSignatureVerifier verifier =
        new CallbackSignatureVerifier(System.getenv("SPARKRAY_WEBHOOK_SECRET"));

byte[] body = request.getInputStream().readAllBytes();      // the raw bytes, before any JSON parsing
WebhookDelivery delivery = verifier.verify(body, request::getHeader);   // throws when not authentic
```

The signature is HMAC-SHA256 over `"<timestamp>.<raw body>"`, compared in constant time, and a
timestamp more than 300 s away is rejected. Answer 2xx quickly, deduplicate on
`delivery.delivery()`, and treat the delivery as a hint: `client.getTask(delivery.taskId())` is the
authoritative record.

## Spend safety

- `quote` is free and read-only; `createTask`, `run`, `retryTask` and `streamText` are paid.
- `SpendGuard.check` fails closed: a missing, empty, malformed, zero or negative amount is no price,
  and no task is created. The worst case is `max(amountUsd, maxAmountUsd)`. All money is `BigDecimal`.
- A guarded create sends `expectedCost` exactly as quoted; a 409 `PRICE_CHANGED` is never
  resubmitted at the higher price.
- `getBalance()` returns `balance`, `available`, `held` and `currency` in USD. A positive balance does
  not guarantee the next task is admitted; the quote is the price signal for one request.

## Uploads, assets, balance and usage

Use `listModelIds()` for the bare model list and `getAssetsUsage()` for storage quota.
Browse Cast with `listAssetEntities("character", cursor, 50)`, starting with a null cursor.
Use `getAssetEntity(id).assets()` for ordered references. For a paid rewrite use
`enhancePrompt(new EnhancePromptRequest(prompt, "text-to-image", "expand", "anime"), key)`.
Before rewriting, check `GET /console/v1/catalog/prompt-enhance` and approve the current
`maxCostUsd` reservation. Generation is a separate paid request. When a rewrite fails with
`outcomeUnknown()`, it may have been charged: send the identical request with `failure.idempotencyKey()`,
and a finished rewrite comes back at no extra cost. A 409 means it is still running or failed; a failed
rewrite is not charged, and needs a new key.

```java
UploadedFile file = client.uploadFile(Path.of("reference.png"));   // upload ticket, PUT, commit
CreateTaskRequest edit = CreateTaskRequest.of("MODEL_ID_FROM_CATALOG",
        Map.of("image", file.uri(), "prompt", "slow dolly in"));  // sparkray://f/... lasts up to 24 h

// Weights already hosted at a direct public HTTPS URL are imported instead of uploaded.
UploadedFile lora = client.importFile("https://example.com/weights/style.safetensors");

Asset saved = client.assets().uploadFile(Path.of("reference.png")); // long-lived sparkray://a/...
AssetPage images = client.assets().list(AssetFilter.all().withKind(AssetKind.IMAGE).withTags("hero"));

Balance balance = client.getBalance();
UsageReport usage = client.getUsage();   // last 30 days (UTC), both ends inclusive
System.out.println(usage.totalSpend() + " USD settled, " + usage.heldUsd() + " USD held");
```

- `uploadFile(path)` infers the media type from the extension; `uploadFile(path, "image/heic")` and
  `uploadBytes(bytes, contentType)` take any media type as a string. A declared upload is at most
  100 MiB (`SparkRayClient.MAX_UPLOAD_BYTES`).
- `importFile(url, token)` accepts a `token` only for `huggingface.co` URLs; it is sent for that one
  download and never stored.
- The asset listing returns every match in one response (no cursor). Filters: kind, one source,
  text search, favorite, models and tags (an asset must carry every tag), and sort.
- The asset library (`client.assets()`) needs the `read_assets` / `manage_assets` permissions; balance
  needs `read_balance` and usage `read_usage`.

## Text models

The `/v1` compatible endpoints work with existing clients for those protocols. For one streamed
answer without another SDK, `streamText` calls `POST /api/v1/jobs/stream` (paid):

```java
StreamedText answer = client.streamText("TEXT_MODEL_ID_FROM_CATALOG",
        Map.of("messages", List.of(Map.of("role", "user", "content", "Say hello"))),
        System.out::print);                      // each piece as it arrives
System.out.println("\ntask " + answer.taskId());
```

A refusal before the stream starts is a `SparkRayApiException`. An error inside the stream, or a
stream that ends without `[DONE]`, is a `SparkRayStreamException` carrying `partialText()` and
`taskId()`. A stream is never retried automatically: a retry is a second paid request.

## Troubleshooting

- **401** — `SPARKRAY_API_KEY` is unset, mistyped, revoked or expired.
- **403 with `PERMISSION`** — the key lacks the capability for that call (for example `run_models`,
  `read_tasks` or `purge_tasks`). Create a key with it; topping up does not help.
- **`QUOTE_UNUSABLE`** — the quote carried no usable price, so nothing was spent. Retry the quote later.
- **403 with `EMAIL_NOT_VERIFIED`** — uploads, file imports and new keys need a verified email address.
  Open the verification link; the same key then works. Running models is not affected.
- **`WAIT_TIMEOUT`**, or any failure with a `taskId()` — the task is still running; call
  `waitForTerminal(taskId)` again.
- **Never ship the key** in a mobile app, desktop binary or browser code. Call from your server.

## Development

```bash
mvn -B verify
```

Runs the unit suite offline against a local `com.sun.net.httpserver` stub, including the contract
checks against the pinned `contracts/openapi.yaml`. Comparing that file with the published contract
needs the network and is opt-in: `SPARKRAY_CHECK_LIVE_CONTRACT=1 mvn -B verify`.

## Links

- [Documentation](https://sparkray.ai/docs)
- [Changelog](CHANGELOG.md)
