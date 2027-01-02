# Changelog

## Unreleased

### Added
- `SparkRayException.taskId()`, `idempotencyKey()`, `outcomeUnknown()` and `expectedCost()`. Every failure
  `run` raises after the task was accepted names the task, and every failure of `createTask`, `retryTask`
  or `run` after the create was sent reports the key it used, generated or not. `outcomeUnknown()` says
  the task may exist; resending the identical request under that key returns it instead of paying twice.
  `enhancePrompt` failures carry the key and `outcomeUnknown()` too, so a rewrite that may have been charged
  can be fetched under its key instead of paid again.
- `SparkRayErrorKind.MODEL_UNAVAILABLE` (40303) and `EMAIL_NOT_VERIFIED` (40310). Both were reported as
  `PERMISSION`, so `kind() == PERMISSION` no longer holds for these two codes. A `switch` expression over
  the enum without a `default` needs the two new cases to compile; code that was compiled against an older
  version and only gets the new jar throws `IncompatibleClassChangeError` when it meets one of them.
- `SparkRayClient.DEFAULT_CREATE_TIMEOUT` and `DEFAULT_ENHANCE_TIMEOUT`.

### Changed
- Creates get 40 seconds by default instead of 30, because the service can take almost 30 to accept a
  task. A `requestTimeout` set on the builder still applies to every call, creates included.
- `enhancePrompt` gets 50 seconds by default instead of 30, because the service can work on a rewrite for 40.
- `getMessage()`, `remediation()` and `describe()` of these failures say how to recover when a task exists
  or may exist. While the outcome is unknown, that replaces advice such as "nothing was created".
- A create whose success response carries no task ID raises `SparkRayProtocolException` with the key;
  the ID is read from `X-SparkRay-Task-Id` first.

### Fixed
- `run` no longer drops the ID of a paid task when a poll is refused, the record is unreadable or the
  thread is interrupted.
- A response with an unreadable timestamp raises `SparkRayProtocolException` instead of an
  `IllegalArgumentException`.
- A 402 with `error.code` `insufficient_balance` is `INSUFFICIENT_BALANCE` whatever its message says.
- `remediation()` for an unverified email address no longer claims that models cannot be run; it blocks
  uploads, file imports and creating API keys.

## 0.2.1 — 2026-12-26

### Fixed
- Replace ambiguous `page(null)` varargs call in `AssetLibraryTest.shortRetryAfterIsStillRetried` with `page()` so `mvn -B verify` compiles cleanly under `-Xlint:all -Werror`.

## 0.2.0 — 2026-12-26

### Added
- `DEFAULT_STREAM_IDLE_TIMEOUT` (5 m) and `Builder.streamIdleTimeout(Duration)` with bounded SSE line-length enforcement in `streamText`.
- Shared lazily initialized default `HttpClient` connection pool reused across default client instances.
- `listModelIds`, `getAssetsUsage`, `listAssetEntities`, `getAssetEntity` and paid `enhancePrompt`.
- `SpendGuard` and `QuoteCheck`: the fail-closed spend guard with `BigDecimal` money (usable amount
  > 0, worst case `max(amountUsd, maxAmountUsd)`, optional ceiling).
- `importFile(url[, token])`: `POST /api/v1/files/import` stores a remote weights file as an upload
  (`token` only for `huggingface.co`, never logged); not retried automatically.
- `streamText(model, input, onText)`: `POST /api/v1/jobs/stream` with the stream rules of the contract
  (status and content type checked first, JSON errors typed, `SparkRayStreamException` with the partial
  text and task ID for an in-stream error or a missing `[DONE]`); never retried. New kinds
  `STREAM_ERROR` and `STREAM_INTERRUPTED`; `StreamedText`.
- `createUploadUrl(String, long)`, `uploadBytes(byte[], String)` and `uploadFile(Path, String)`: the
  contract takes any media type as a string; `UploadContentType` stays as a convenience.
  `SparkRayClient.MAX_UPLOAD_BYTES` (100 MiB, the contract's ceiling for a declared upload).
- `SparkRayClient.run(request, maxCostUsd[, idempotencyKey])`: quote, check, create with
  `expectedCost`, wait; raises `SparkRayTaskFailedException` for a failed, expired or canceled task.
- `SparkRayErrorKind` and `SparkRayException.kind()`, covering both response dialects;
  `SparkRayApiException.errorType()` / `errorCode()` for `/v1` errors.
- `SparkRaySpendGuardException` (`QUOTE_UNUSABLE`, `BUDGET_EXCEEDED`) and `SparkRayTaskFailedException`.
- `listAllTasks(filter)` cursor walk; `retryTask(taskId, key, expectedCost)`;
  `CreateTaskRequest.withExpectedCost(...)`; `TaskRecord.reviewPending()`;
  `TaskErrorCode.REVIEW_PENDING` and `SUBMISSION_REJECTED`.

### Changed
- Task create, get, list and purge use the unified endpoints: `POST /v1/tasks` (202, top-level
  `taskId`), `GET /v1/tasks/{id}`, `GET /v1/tasks` (`data`, `has_more`, `next_cursor`) and
  `DELETE /v1/tasks/{id}/content`.
- `TaskQuote` models the real quote fields (`amountUsd`, `amount`, `maxAmountUsd`, `serverTime`,
  `priceType` ...). The quote request sends only `model` and `input`.
- `CreateTaskRequest` sends the webhook as `webhookUrl` and has no quote token.
- Every create and retry carries an `Idempotency-Key`; one is generated when you pass `null` and is
  reused by the client's own retries. Keys may be up to 255 characters.
- Retries: 2 by default; 42901 / "too many active tasks" and any `Retry-After` above 60 s are
  surfaced at once; 408 is no longer retried. A 5xx with an empty or unreadable body is retried.
- `waitForTerminal` defaults to the task's `deadlineAt` plus 60 s, disables nested `getTask` retries,
  backs off progressively up to 20 s with post-clamp ±25% jitter, honors `Retry-After` (seconds and
  HTTP-date, +0..25% jitter) and `X-SparkRay-Poll-After-Ms` hints (while honoring explicit
  `Builder.pollInterval`), keeps polling through `review_pending` and transient poll failures
  (including HTML 429/5xx gateway responses), and clamps huge numeric wait headers safely.
- `Balance` is `balance`, `available`, `held`, `currency`.
- `CallbackSignatureVerifier` implements the contract scheme: `X-SparkRay-Signature: v1=<hex>`
  HMAC-SHA256 over `"<timestamp>.<raw body>"`, `X-SparkRay-Previous-Signature`, 300 s tolerance.
  `WebhookDelivery` carries the event, delivery ID and task fields.
- `contracts/openapi.yaml` is the canonical v2 contract. The live contract comparison is opt-in.
- `AssetFilter` sends the contract's list parameters: `kind`, one `source`, `q`, `favorite`,
  repeatable `model` (`withModels`) and `tag` (`withTags`), and `sort`. The asset listing is not
  paginated: `list` returns every match in one response and `listAll` is a thin convenience over it.
- `Asset` reads the signed URL from the contract's `url` / `urlExpiresAt` (still exposed as
  `previewUrl()` / `preview()`), and gains `tags()` and `existing()`.
- `CreateAssetRequest` sends only `source`, `taskId`, `key`, `fileId` and `name`;
  `fromTaskOutput(taskId)` saves a task's only output. Default asset names are cut to 120 characters.
- `UsageReport` matches the usage response: `timeZone`, `pendingCalls`, `heldUsd`, `origins` and
  `keys` (new `UsageByOrigin` and `UsageByKey`), `UsageByModel.lastUsedAt`; `to` is inclusive and the
  default period is the last 30 days. New `getUsage(from, to, model, state, origin)` sends the
  contract's filters.

### Removed
- `quoteId`, `estimatedCost`, `maxCharge`, `expiresAt` on quotes; `TaskQuote.expired`;
  `CreateTaskRequest.withQuote` and `quoteId`.
- `run(request, key)` without a ceiling, and the `createTask` / `run` overloads taking a retention
  `Duration` (no handler reads the header).
- `SparkRayAssets.characters()`, `SparkRayAssets.usage()`, `AssetFilter.withEntityId` and the
  types behind them (use the new client methods above); `SparkRayApiException.assetErrorReason()` and
  `AssetErrorReason`; the funding breakdown on `Balance` (`FundingOverview`, `FundingGrant`,
  `CreditFacility`).
- `AcceptedTask.deadlineAt` (not sent by the API).
- `AssetSource.URL` and `CreateAssetRequest.fromUrl` (the contract accepts only `task_output` and
  `upload`), and `CreateAssetRequest.fromTaskOutput(taskId, index)` (the contract has no `index`).
- `AssetFilter.withSources`, `withCollectionId`, `withCursor` and `withLimit` (not parameters of the
  asset listing); `Asset.updatedAt` and `Asset.modelName` (not sent by the API).
- `UsageReport.currency` (not sent by the API).
- The per-type upload ceilings of `UploadContentType` (10 MiB / 90 MiB / 2 GiB were not contract
  numbers); `maxBytes()` now returns the single contract ceiling for every type.

### Fixed
- A 400 from `GET /v1/tasks` for an invalid filter or cursor arrives in the envelope dialect; it is now
  read as such, so `reason()` (`INVALID_FILTER`), `businessCode()` and `requestId()` are kept.
- `TaskFilter` documentation: a date `to` includes that whole day, and the default page size is 50.
- `getModel` sent the model ID as one encoded path segment (`publisher%2Fmodel%2Ftask`); the contract
  sends it as path segments (`/api/v1/models/publisher/model/task`).
- `SparkRayApiException.java` declared a class extending itself, so 0.1.0 sources could not compile.
- `review_pending` was read as a failure.

## 0.1.0 - 2026-12-09

- Initial public release of `ai.sparkray:sparkray-java`.
- Java 17+ SDK built on `java.net.http.HttpClient` covering model catalog, USD quotes, task lifecycle, uploads, asset library, balance/usage, and HMAC webhook verification.
