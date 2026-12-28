---
id: OBS-01
title: OpenTelemetry tracing with the GenAI semantic conventions
status: done   # not-started | in-progress | done | blocked | skipped
needs: [GW-01, FND-02]
owner: —
updated: 2026-12-28
references:
  - https://github.com/open-telemetry/semantic-conventions-genai/blob/v0.1.0/docs/gen-ai/client-inference.md
  - https://github.com/open-telemetry/semantic-conventions-genai/blob/v0.1.0/docs/gen-ai/client-embeddings.md
  - https://github.com/open-telemetry/semantic-conventions/blob/main/docs/http/http-spans.md
  - https://github.com/w3c/trace-context/blob/main/spec/51-security.md
  - https://github.com/w3c/trace-context/blob/main/spec/20-http_request_header_format.md
  - https://github.com/open-telemetry/opentelemetry-java/blob/v1.62.0/sdk/trace/src/main/java/io/opentelemetry/sdk/trace/SdkSpanBuilder.java
  - https://github.com/open-telemetry/opentelemetry-java/blob/v1.62.0/sdk/trace/src/main/java/io/opentelemetry/sdk/trace/export/BatchSpanProcessor.java
  - https://github.com/open-telemetry/opentelemetry-java/blob/v1.62.0/exporters/common/src/main/java/io/opentelemetry/exporter/internal/http/HttpExporter.java
  - https://github.com/open-telemetry/opentelemetry-java/blob/v1.62.0/exporters/otlp/all/src/main/java/io/opentelemetry/exporter/otlp/http/trace/OtlpHttpSpanExporterBuilder.java
  - https://github.com/spring-projects/spring-boot/blob/v4.1.2/platform/spring-boot-dependencies/build.gradle
  - https://github.com/spring-projects/spring-boot/tree/v4.1.2/module/spring-boot-micrometer-tracing-opentelemetry
  - https://github.com/spring-projects/spring-framework/blob/v7.0.10/spring-web/src/main/java/org/springframework/web/server/adapter/WebHttpHandlerBuilder.java
  - https://github.com/spring-projects/spring-framework/blob/v7.0.10/spring-webflux/src/main/java/org/springframework/web/reactive/function/server/support/RouterFunctionMapping.java
  - https://github.com/Kotlin/kotlinx.coroutines/blob/1.11.0/reactive/kotlinx-coroutines-reactor/src/Mono.kt
---

# OBS-01: OpenTelemetry tracing

## 1. Context and goal

A platform team that sees a slow or failed call has log lines and a request ID, but cannot see where the time went or what the provider answered. After this item every `/v1` and `/admin` request is one trace: a server span, a span per pipeline stage, and on a model call the model, tokens, finish reasons and time to first chunk under the names of the OpenTelemetry GenAI conventions.

It serves pillar 4 (every call has a trace) without breaking pillar 5 (no prompt text recorded) or pillar 2 (low overhead).

It comes first in the cost and cache batch because COST-01, COST-02, RL-01 and CACHE-01 follow. RL-01 and CACHE-01 each add a pipeline stage, and COST-02 reads the same `StreamSummary` this item extends. The stage API must be cheap to extend and hard to misuse.

## 2. Scope

### In
- `gateway-core`, new package `.trace`: `RequestTracer`, `ServerTrace`, `RequestTrace`, `StageSpan`, `Stage`, `StageResult`, the `stage` helper. `StreamSummary` gains four facts. `ChatCompletionService` and `EmbeddingService` open the model-call spans.
- `gateway-infra`, new package `.otel`: the OpenTelemetry SDK, the OTLP exporter, the only place with attribute names.
- `gateway-app`: the server span, the auth span, `traceId` in the log pattern, `llmgw.tracing.*` properties, wiring.
- `ARCH-1` and `checkCoreClasspath` forbid all of `io.opentelemetry` and `io.micrometer` in core.
- `tools/smoke/tracing.sh`; the `observability` systems entry.

### Out
- Metrics, exemplars and dashboards (OBS-02). Structured logs, `spanId` in logs and opt-in content (OBS-03).
- Spans for limits, cache, cost and routing: each item adds its own through the recipe in section 5.
- Spans inside an adapter, Postgres or the embeddings lane; a span per retry or fallback (RTE-02).
- `traceparent` on provider calls. An agent run's own trace (AGT-08).
- A database migration: none.

### What each later item changes

| Item | Change at this seam |
|---|---|
| RL-01, CACHE-01, GRD-01 | One `Stage` variant and one mapping branch each. CACHE-01: `gen_ai.response.cached` is not in the pinned v0.1.0. |
| COST-02 | `StreamSummary.responseId`, `responseModel` and `finishReasons` are available to its event. |
| RTE-01 | `gen_ai.request.model` is `Deployment.model`, the name sent to the provider; an alias would be a new `llmgw.*` attribute. |
| RTE-02 | The model-call span already covers retries and fallback, as the convention asks. If attempts need spans, they are children of `StageSpan`; that method is added then. |
| OBS-02 | Failures of a stream after commit are `StreamOutcome`, not the HTTP status. |
| AGT-08 | A request that carries `traceparent` has a span link to the caller's span ([ADR-023](../DECISIONS.md#adr-023)). |

## 3. Acceptance criteria

- [x] A chat, a stream, an embeddings call and an admin call each give exactly one trace with the spans of section 5, names, kinds and parents included.
- [x] A model-call span carries the attributes of the section 5 table, including tokens, finish reasons and, on a stream, `gen_ai.response.time_to_first_chunk` in seconds.
- [x] A stream's span ends exactly once when it completes, fails before or after commit, is cancelled, or crashes; no model-call span exists when the client leaves before the body is subscribed.
- [x] A 401, 404, 405, 400 and 503 each give a server span with the real status, no raw path and no query.
- [x] No canary (prompt, completion, tool arguments, team key, admin key, provider key, provider message, key in a path, query or `model`, `x-client-request-id`) appears in the bytes POSTed to an OTLP receiver.
- [x] An inbound `traceparent` never sets the trace ID or the sampling decision; a valid one is a span link. No `traceparent`, `tracestate` or `baggage` reaches a provider.
- [x] `traceId` is on every log line that has a `requestId`, the mapper's included.
- [x] With no endpoint nothing is exported and every existing test passes. With the endpoint closed or hung, requests keep their status, there is no ERROR line, and shutdown takes at most `shutdown-timeout` longer.
- [x] 2000 chats, embeddings and streams at concurrency 32 pass BlockHound from the first request at sampling 1.0.
- [x] No Micrometer registry, no Micrometer tracing bridge and no metrics export is added to the classpath.
- [x] `verify-gates` green (coverage: core ≥ 80%, overall ≥ 70%)
- [x] Smoke scenarios in section 8 pass (`gateway-smoke`), report in `docs/knowledge/runs/`
- [x] Eval: n/a, no threshold, classifier or routing policy changes
- [x] Living docs updated (`docs-update`), including the systems entry

## 4. Contract

The HTTP API does not change: no new path, status, header, body member or error code. ADR-004 compatibility is unaffected.

- **Inbound `traceparent`:** accepted and used only for a span link. A malformed or repeated one is ignored, never a 400. `tracestate`, `baggage` and `b3` are not read.
- **Response:** no trace ID header. A user reports `x-request-id`, which is on the server span and beside `traceId` in the log.
- **Log line:** `[requestId] [teamId] [traceId] `. The first two keep their place, since tests and scripts match them.

## 5. Design

### Modules and ports

**`gateway-core`, `.trace`.** Typed facts, never attribute names or free text. A request's trace is a value passed as a parameter, as `RequestId` is.

```kotlin
/** Opens the trace of one request. Neither blocks nor throws. */
interface RequestTracer {
    /** [traceparent] is the caller's, unverified: it can only become a link (ADR-023). */
    fun begin(method: String, scheme: String?, traceparent: String?): ServerTrace
}

/** What a stage needs. Its spans are children of the request's server span. */
interface RequestTrace {
    fun begin(stage: Stage): StageSpan
}

interface ServerTrace : RequestTrace {
    val traceId: TraceId
    /** The first call wins. */
    fun end(result: ServerResult)
}

fun interface StageSpan {
    /** The first call wins. Does not suspend: it can run in a cancelled coroutine. */
    fun end(result: StageResult)
}

object Untraced : RequestTrace

sealed interface Stage {
    data class Authentication(val scope: AuthScope) : Stage          // TEAM, ADMIN
    data class Chat(val deployment: Deployment, val stream: Boolean) : Stage
    data class Embeddings(val deployment: Deployment) : Stage
}

data class StageResult(val ending: Ending, val generation: Generation? = null)

sealed interface Ending {
    data object Passed : Ending
    data class Failed(val status: Int, val code: String) : Ending    // from GatewayError.toReply
    data object Cancelled : Ending
    data object Crashed : Ending
}

data class Generation(
    val responseId: String?,
    val responseModel: ModelName?,
    val finishReasons: List<FinishReason?>,                          // by choice index; null: never arrived
    val usage: Usage?,
    val timeToFirstChunk: Duration? = null,
)

data class ServerResult(
    val status: Int?,                                                // null when nothing was committed
    val route: String?,
    val requestId: RequestId?,
    val team: TeamId?,
    val errorCode: String?,
    val disconnected: Boolean,
)
```

The helper is how a `suspend` stage gets its span. It is the whole cost of a new stage at the call site:

```kotlin
suspend inline fun <T> RequestTrace.stage(stage: Stage, result: (T) -> StageResult, block: () -> T): T {
    val span = begin(stage)
    var ending: StageResult? = null
    try {
        return block().also { ending = result(it) }
    } finally {
        // Recorded, never caught: a cancellation and a bug both propagate unchanged.
        span.end(ending ?: StageResult(if (currentCoroutineContext().isActive) Ending.Crashed else Ending.Cancelled))
    }
}
```

- `ChatCompletionService.complete` and `.stream` and `EmbeddingService.embed` take `trace: RequestTrace` with no default, so no caller can forget it. `ChatCompletionService` also takes a `TimeSource` for the time to first chunk, not the shared `Clock`: `BlockHoundIntegrationTest` asserts which threads read that one.
- A stage that takes no request, such as the resolver, is not touched.

**`gateway-infra`, `.otel`.** Owns `opentelemetry-sdk` and `opentelemetry-exporter-otlp`.

| File | Holds |
|---|---|
| `OtelTracing` | `class OtelTracing(config: OtelTracingConfig) : RequestTracer, AutoCloseable`: SDK, sampler, batch processor, exporter, `warmUp()`, `close()` |
| `SpanMapping` | One exhaustive `when` from `Stage`, `StageResult` and `ServerResult` to name, kind, attributes and status |
| `Attributes` | Every attribute name, with the pinned convention version |
| `SafeLabel` | The bound on model, response ID, finish reason and code |
| `ReportingSpanExporter` | Wraps the exporter: one WARN when exports start failing, one INFO on recovery |

No public signature has an OpenTelemetry type, and the dependencies are `implementation`, so neither `gateway-app` main nor `gateway-providers` can compile against the SDK. The build keeps one place for spans, with no new Konsist rule. Tests in `gateway-app` get the SDK through `gateway-infra`'s new `testFixtures`: `RecordingTracing`, the real `OtelTracing` over `InMemorySpanExporter` with a synchronous processor.

**`gateway-app`.**

| Class | Role |
|---|---|
| `.trace.ServerSpan` | Per request, mutable, `@Volatile` fields: the `ServerTrace`, the exchange, request ID, team, error code. `end` is called once by the decorator. |
| `.trace.ServerSpanDecorator` | `HttpHandlerDecoratorFactory`, outside Spring's handler chain: begins the span on subscription and ends it in `doFinally` |
| `.request.RequestContext` | Gains `span: ServerSpan?`; `trace` is its `RequestTrace`, or `Untraced` |
| `.request.RequestContextWebFilter` | Takes the `ServerSpan` from the Reactor context, gives it the exchange and request ID, adds `traceId` to MDC |
| `.auth.AuthWebFilter` | Wraps `authenticate` and `check` in `stage(...)`, not the rest of the chain; sets the team |
| `.error.GatewayErrorWebExceptionHandler` | Sets the error code from the reply, before and after commit; adds `traceId` to its MDC |
| `.chat.ChatHandler` | Passes `context.trace`; sets the server span's error code from a `Failed` or `Crashed` summary |
| `.config.TracingConfiguration`, `TracingProperties` | The only code that names `.gateway.infra.otel` (ARCH-12); `close()` is Spring's inferred destroy method |

### Spans

A stage gets a span when it does I/O or takes a policy decision about the request. Resolving a model and writing a reply are neither; the gap between two spans shows their time.

```
POST /v1/chat/completions   SERVER    subscription to the response's last signal
├── auth                    INTERNAL  authenticate() or check(), not the chain
└── chat gpt-4o             CLIENT    port call; a stream: until the flow ends
```

| Request | Spans |
|---|---|
| Chat, chat stream | server, `auth`, `chat {model}` |
| Embeddings | server, `auth`, `embeddings {model}` |
| Admin | server, `auth`. The operation is one statement, so a third span would repeat the remainder. |
| 401, or 503 from the team store | server, `auth` |
| 404, 405 under `/v1` or `/admin` with a valid key; a body that is a 400 or 413 | server, `auth` |
| Unknown path outside both | server |
| No adapter, or a member the adapter refuses with no upstream call | server, `auth`, model-call span with `error.type`. The span is the gateway's model operation, not an HTTP exchange, so it exists and fails fast. |
| Embeddings refused by the budget before the service | server, `auth` |
| `/actuator/**` | none: health probes would be most of the traces |
| Refused by Netty before WebFlux (400, 431) | none; no request ID exists either |

**Names.** `{method} {route}`, the route being the matched `PathPattern`; with no match, `{method}`. An unknown method is `HTTP` with `http.request.method=_OTHER`. A path never becomes a name.

**Attributes.** Set when the span ends, so a rejected model name is never written first.

| Span | Attribute | Value |
|---|---|---|
| server | `http.request.method`, `url.scheme`, `http.route`, `http.response.status_code` | scheme only `http` or `https`; status only when the response was committed |
| | `http.response.header.x-request-id` | string array with the request ID (ADR-015) |
| | `llmgw.team.id` | when authenticated |
| | `llmgw.error.code` | the ADR-015 code of any error reply or in-band error |
| | `error.type` | the same code, on a 5xx or a failure after commit |
| | `llmgw.client.disconnected` | `true` when the subscription was cancelled |
| `auth` | `llmgw.auth.scope` | `team`, `admin` |
| | `llmgw.error.code`; `error.type` on a 5xx | |
| model call | `gen_ai.operation.name` | `chat`, `embeddings` |
| | `gen_ai.provider.name` | `Deployment.provider`: `openai`, `anthropic` |
| | `gen_ai.request.model`, `gen_ai.response.model` | through `SafeLabel` |
| | `gen_ai.request.stream` | `true`, only when streaming |
| | `gen_ai.response.id`, `gen_ai.response.finish_reasons` | chat only; a choice whose reason never arrived is `error` |
| | `gen_ai.response.time_to_first_chunk` | seconds, double; absent when no output came |
| | `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens` | cached input included (ADR-020); no output on embeddings |
| | `gen_ai.usage.cache_read.input_tokens` | when above 0 |
| | `llmgw.usage.estimated` | `true`, only when estimated |
| | `llmgw.deployment.id` | |
| | `error.type`, `llmgw.cancelled` | |

**Status.** `Error` on the server span for a 5xx, a failure after commit or a crash; a 4xx leaves it unset, as the HTTP convention says. On `auth`, `Error` for a 5xx only: a refused key is the stage working. On a model call, any failure is `Error`. A cancellation is unset with `llmgw.cancelled=true`. A status description is never set and an exception never recorded.

**Deviations from the conventions, on purpose.** `url.path` is required and omitted, because keys get pasted into paths (`PathNoLeakTest`). Client address, user agent, `server.address`, sampling parameters, `gen_ai.request.choice.count`, `gen_ai.output.type`, the embedding dimension count and encoding formats, cache-write and reasoning tokens are omitted: the last seven sit in `extras`, and ADR-018 makes reading them a promotion no core policy needs yet. GW-05's hand-off of the two embedding members moves to CACHE-02, which promotes them.

### The stream span

1. **Opened** inside the cold flow of `ChatCompletionService.stream`, after `resolve` and before `port.stream`. The handler has returned by then.
2. **Ended** in the existing `finally`, from the same `StreamSummary` as `onEnd` and before it, so a throwing `onEnd` cannot lose the span. One place covers all four outcomes, and a terminal event beats a late cancellation, as ADR-019 says.
3. **Client gone before the body is subscribed:** the flow never runs, so no span was begun and none can leak. The server span ends with `llmgw.client.disconnected`.
4. **Order on a cancel:** the server span can end a moment before the stream's span, because cancellation reaches the coroutine asynchronously. A child that ends after its parent is valid, and it is exported on its own. Nothing waits for it.
5. A client that closes mid-write can complete the write normally ([gotcha](../knowledge/gotchas/reactor-netty-close-completes-the-write-mono-normally.md)), so `llmgw.client.disconnected` is missing on a mid-stream close (0 of 10 in the smoke run; 5 of 5 set on a non-stream disconnect). `llmgw.cancelled` on the `chat` span is the reliable sign.

`StreamSummary` gains, with `StreamTally` as the source:

| Field | Definition |
|---|---|
| `responseId: String?` | `id` of the latest forwarded chunk; null when none was forwarded or it is blank |
| `responseModel: ModelName?` | `model` of the same chunk |
| `finishReasons: List<FinishReason?>` | One per choice index seen, in index order; the last reason received, else null |
| `timeToFirstChunk: Duration?` | From just before `port.stream` is collected to the first chunk with output: a non-empty `content` or tool-call text in any choice, the characters `StreamTally` already counts. Null when none came |

OpenAI's first chunk holds only a role, and v0.1.0 says an empty start event is not a chunk. So this is not the `ttftMs` of the log line, which runs from handler construction to the first chunk of any kind; both stay, and the glossary says which is which. A stream whose only output is a refusal or reasoning member in `extras` has none.

Tokens on a failed or cancelled call: provider usage when it arrived, else the flagged estimate if the stream had started, else absent, because nothing suggests the provider worked.

### Context propagation

There is no ambient context. The trace is a value; OpenTelemetry's `makeCurrent()`, `Hooks.enableAutomaticContextPropagation`, `PropagationContextElement` and the `spring.reactor.context-propagation` property are not used (ADR-OBS-01-001).

| Hop | What must be true |
|---|---|
| `HttpHandler` to the first filter | The decorator's `contextWrite` is outside the chain, so `CoWebFilter`'s `mono { }` sees `ServerSpan` in `coroutineContext[ReactorContext]`. Absent means untraced, not an error: unit tests call filters directly. |
| Filter to filter to handler | `RequestContext` travels as it does today |
| Handler to the stream flow | `context.trace` is captured as an argument when the flow is built; `minusKey(Job)` cannot lose it |
| Handler to the embeddings lane, R2DBC and `WebClient` threads | Nothing: the span is held by the calling coroutine, and those layers open none |
| Filter to the mapper | Through the exchange attribute, as the request ID does |
| Log lines | `traceId` is in the `MDCContext` map the filter builds, so it appears where `requestId` does. Reactor operator callbacks have neither, as today. |

### Data

n/a: no table, Redis key or topic. Traces are not a source of truth; the ledger (COST-02) is.

### Flow

Section 5, Spans. `docs/diagrams/sequence-chat-completion.md` changes one line: its last bullet names the stages that have a span instead of "each participant".

### Failure model

Tracing fails open: no failure here changes a response.

| Case | Behaviour |
|---|---|
| No endpoint | `Sampler.alwaysOff()` and no processor. The SDK still generates a trace ID (`SdkSpanBuilder` returns `Span.wrap` of a real context), so logs keep `traceId` at the cost of no recording. |
| Collector down, or answering an error | `end()` is a queue offer. The worker thread fails the batch and drops it after the exporter's own retries. The queue holds 2048 spans and drops the rest. One WARN names the exception class or status and the spans lost since start, then at most one per 5 minutes however often the collector recovers, with one INFO for the recovery from an outage that was warned about. Spans the full queue drops are not in the count, and the line says so. |
| Collector accepts and hangs | `export-timeout` ends the attempt; the same path |
| Shutdown | `close()` waits for the flush up to `shutdown-timeout`, then returns. The worker is a daemon thread. Streams still open at shutdown are cancelled before beans are destroyed, so their spans are in the flush. |
| Process killed | Spans still open and at most 1 s of finished ones are lost. |
| A bug in the mapping | `begin` and `end` catch, count and log a WARN with the class name on the first of each 1000; the request continues. |

`HttpExporter` logs a refused connection at `SEVERE`, which reaches Logback as ERROR with a stack trace. Its logger is `off` in `application.yaml` and `ReportingSpanExporter` replaces it, so an outage of the collector is never an ERROR.

No retry, idempotency key or fail-closed rule applies. The provider, Redis and Postgres are not called by this system.

### Observability

This item is the observability. **Never recorded**, on any span, at any level:
- prompt, completion, tool, thinking and embedding text; provider messages; exception messages and stack traces;
- paths, queries, header values other than the gateway's request ID; the client's `x-client-request-id`, which is free text;
- keys, key hints and key IDs.

`SafeLabel` admits 1 to 128 characters of `A-Z a-z 0-9 . _ : / @ + -`, starting with a letter or digit, and nothing in which a part starts with `sk-` or `llmgw_`, at the start or after any character that is not a letter or digit (`openai/sk-…`, not `task-…`); anything else is `_other`. When the code is `model_not_found` the model is left out altogether and the name is only `chat`. What remains is a secret of no known shape in `model` on a call that fails another way; that is accepted. `SpanLimits` also cuts every attribute at 256 characters.

### Configuration

| Property | Default | `local` | Rule |
|---|---|---|---|
| `llmgw.tracing.otlp-endpoint` | `${LLMGW_OTLP_TRACES_ENDPOINT:}` | `http://127.0.0.1:${LLMGW_OTLP_HTTP_PORT:4318}/v1/traces` | Blank turns export off. Else absolute `http` or `https` with a host and a path, no user info, query or fragment |
| `llmgw.tracing.sampling-ratio` | `1.0` | `1.0` | 0..1, the share of traces recorded |
| `llmgw.tracing.export-timeout` | `5s` | same | Positive, at most 30s |
| `llmgw.tracing.shutdown-timeout` | `3s` | same | Positive, at most 30s |

Constants: queue 2048, batch 512 (the SDK's), delay 1 s (the SDK's 5 s loses more on a kill). Validated by `toConfig()` in the bean method, naming properties and not values. The SDK's autoconfigure module is absent, so `OTEL_*` variables of the shell have no effect.

Both test `application.properties` keep the blank default. `StartupFailureTest` starts the `local` profile, so it passes a blank endpoint and cannot reach the dev collector.

**Dependencies**, versionless from the Boot BOM, which imports `opentelemetry-bom` 1.62.0:

| Module | Artifact |
|---|---|
| `gateway-infra` main | `io.opentelemetry:opentelemetry-sdk`, `io.opentelemetry:opentelemetry-exporter-otlp` (brings its OkHttp sender) |
| `gateway-infra` test and testFixtures | `io.opentelemetry:opentelemetry-sdk-testing` |

Not added: `spring-boot-starter-opentelemetry`, `micrometer-tracing-bridge-otel`, `micrometer-registry-otlp`, `opentelemetry-semconv`.

### Adding a stage (the recipe for RL-01, CACHE-01 and later)

1. A failing row in `SpanMappingTest`.
2. A `Stage` variant in core, and a field on `StageResult` only if the stage has facts of its own. Facts are numbers, enums and value classes, never a `String` from a client or provider.
3. Its branch in `SpanMapping`. The `when` is exhaustive, so the build fails without it.
4. The variant in `OtelTracing.rehearse`, the warm-up before the first request. Nothing fails if it is missed.
5. `trace.stage(Stage.X, ::toResult) { port.call(...) }`.

## 6. Reuse

- [ADR-015](../DECISIONS.md#adr-015): request ID on the server span, never the trace ID. ADR-018, ADR-019, ADR-020: facts read, stream outcome, meaning of `inputTokens`. ADR-022: team identity.
- [`request-context-coroutine-element`](../knowledge/patterns/request-context-coroutine-element.md): `ServerSpan` travels on it.
- [`cold-event-flow-commits-at-first-frame`](../knowledge/patterns/cold-event-flow-commits-at-first-frame.md): the once-only end report the stream span uses.
- [`one-error-funnel`](../knowledge/patterns/one-error-funnel.md): one table gives `error.type`; one mapper sets it.
- [`architecture-rule-with-violating-fixture`](../knowledge/patterns/architecture-rule-with-violating-fixture.md): the ARCH-1 fixture.
- `EventLoopWarmup` as the precedent for startup warm-up; `UpstreamConfig` validation style; `tools/smoke/team-key.sh`.
- New: [`explicit-trace-with-typed-stage-facts`](../knowledge/patterns/explicit-trace-with-typed-stage-facts.md).

## 7. Execution plan

Each step is test first and leaves the build green. Paths are shortened to the package. Claims P1 to P12 are in section 8.

- [x] **Step 1: spikes on the riskiest claims (P1 to P4, P6).** Throwaway tracer, then the real tests. `ServerSpanDecoratorTest`, `gradle/libs.versions.toml`, `gateway-infra/build.gradle.kts`. Stop and take the fallback of any claim that fails before step 5.
- [x] **Step 2: core port and ARCH-1.** `core/trace/{RequestTracer,Stage,StageResult}.kt`, `StageHelperTest`; `core/src/testFixtures/.../trace/RecordingTrace.kt`; `ArchitectureRules.kt`, a fixture `arch-1-core-imports-telemetry` with its test case, `llmgw.kotlin-core.gradle.kts`.
- [x] **Step 3: stream facts.** `core/chat/{ChatStream,StreamTally}.kt`, `StreamTallyTest`: ID, model, reasons by index, time to first chunk with `TestTimeSource`, role-only first chunk, tool-call output.
- [x] **Step 4: model-call spans in core.** `core/chat/ChatCompletionService.kt`, `core/embedding/EmbeddingService.kt` and their tests; the callers `ChatHandler`, `EmbeddingHandler` and their configurations pass `Untraced` for now.
- [x] **Step 5: the OTel adapter.** `infra/otel/*`, `SpanMappingTest`, `SafeLabelTest`, `OtelTracingTest`, `ReportingSpanExporterTest`; `testFixtures/.../RecordingTracing.kt`; `detektTestFixtures` and the Kover exclusion, as in `gateway-core/build.gradle.kts`.
- [x] **Step 6: server span.** `app/trace/{ServerSpan,ServerSpanDecorator}.kt`, `app/config/{TracingConfiguration,TracingProperties}.kt`, `app/request/*`, `app/error/GatewayErrorWebExceptionHandler.kt`, both YAML files; `ServerSpanDecoratorTest`, `TracingPropertiesTest`, `TraceLogCorrelationTest`.
- [x] **Step 7: stages in the app.** `app/auth/AuthWebFilter.kt`, `app/chat/ChatHandler.kt`, `app/embedding/EmbeddingHandler.kt` with the real trace; `TraceTreeTest`.
- [x] **Step 8: BlockHound and export failures.** `OtelTracing.warmUp()`, `TracingBlockHoundTest`, `ExporterFailureTest`, `StartupFailureTest`.
- [x] **Step 9: leaks and end to end.** `SpanNoLeakTest`, `PathSpanNoLeakTest`, then in `integrationTest` `TraceEndToEndTest` and `SpanNoLeakIntegrationTest`.
- [x] **Step 10: smoke and docs.** `tools/smoke/tracing.sh`, the `gateway-smoke` skill's trace line, `systems/observability.md` with its CLAUDE.md row, `request-context-and-errors`, `provider-adapters`, glossary (server span, stage span, trace ID, time to first chunk against TTFT), the sequence diagram, `INDEX.md`, CLAUDE.md "Built today".

## 8. Tests

- **Core unit (TDD):**
  - `StageHelperTest`: passed, failed, cancelled, crashed; the span ends once; the exception is the one thrown; `Untraced` works.
  - `ChatCompletionServiceTest`, `ChatCompletionServiceStreamTest`, `EmbeddingServiceTest` with `RecordingTrace`: one span per call; the four stream outcomes; failure before and after `Started`; a flow never collected begins no span; a throwing `onEnd` still ends the span; `Busy` is `gateway_overloaded`.
- **`gateway-infra`, `test`:**
  - `SpanMappingTest`: one row per `Stage` and `Ending`, comparing the whole attribute map, so an extra attribute fails.
  - `OtelTracingTest`: parents, new root under an inbound `traceparent` with either sampled flag, link present or absent, trace ID with no endpoint, second `end` ignored, `close()` bounded.
- **`gateway-app`, `test` (Spring context, no Docker, sampling 1.0):**
  - `TraceTreeTest`: the table of section 5, over a real socket with `RecordingTracing` and the fake ports.
  - `ServerSpanDecoratorTest`: final status after the mapper, 401, 404, 405, 500, after commit, disconnect before and during the body, `/actuator/health` untraced.
  - `TracingBlockHoundTest`: the four loads of `BlockHoundIntegrationTest` with the real batch processor and a closed endpoint, so the export path fails under load too.
  - `ExporterFailureTest`: closed port and `BlackHoleServer`; statuses unchanged, no ERROR line counted from a mark, one WARN, context close bounded.
  - `SpanNoLeakTest`, `PathSpanNoLeakTest`: an in-JVM `com.sun.net.httpserver.HttpServer` as the OTLP receiver; canaries are searched in the raw bytes, and `x-request-id` is found first, so an empty export cannot pass. The path cases are those of `PathNoLeakTest`; a key in `model` is a case.
- **Integration (Testcontainers, mock provider), `integrationTest`:**
  - `TraceEndToEndTest`: chat, stream, embeddings through both real adapters; attributes equal the mock's usage, ID and reasons; a client cancel; an Anthropic refusal has a `chat` span and no journal entry; the journal holds no `traceparent`, `tracestate` or `baggage` although the client sent them.
  - `SpanNoLeakIntegrationTest`: `StreamNoLeakIntegrationTest`'s scenarios, asserting on exported bytes, with its proof that each canary was in play.
  - No collector container is added (ADR-OBS-01-007).
- **Smoke scenarios (`gateway-smoke`), `tools/smoke/tracing.sh`:** each request sits alone in a time window, and Jaeger is polled for up to 30 s at `/api/v3/traces?query.service_name=gateway-app&query.start_time_min=…&query.start_time_max=…`; an empty search is a 404 there, so 404 means "not yet".
  1. Chat, stream, embeddings, admin list: span names, and the response's `x-request-id` in the trace.
  2. The stream has `gen_ai.response.time_to_first_chunk`; tokens match the reply's usage.
  3. 401 and an unknown path holding a canary: the server span exists and the canary does not.
  4. A client `traceparent` with a fixed trace ID, sampled flag `00`: the trace is found under another ID, with a link.
  5. No prompt or completion canary in any reply read; the window must hold the request ID first.
  6. `COLLECTOR_FAULT=1`: stops `otel-collector`, sends 50 requests, expects 200s, no ERROR in `GATEWAY_LOG` and one WARN, starts it again, and expects a new trace to arrive.
  7. By hand: `SIGTERM` with the collector stopped; note the time.
- **Eval (`ai-eval`):** n/a, no threshold, classifier or routing policy.

### Claims not run, and what proves them

Read in the source of the pinned versions, or library knowledge; none was executed for this spec.

| # | Claim | Basis | Proved by | If false |
|---|---|---|---|---|
| P1 | An `HttpHandlerDecoratorFactory` bean wraps the filters and the mapper, on Boot's server too | Source of `WebHttpHandlerBuilder` | `ServerSpanDecoratorTest` "a 404 has its final status" | Wrap the `HttpHandler` bean in a `BeanPostProcessor` |
| P2 | `ReactorContext` in the first `CoWebFilter` holds what the decorator wrote | Source of `Mono.kt` | same, "the filter sees the span" | Override the filter's `Mono`-returning method, read `Mono.deferContextual`, store an exchange attribute |
| P3 | `doFinally` fires once for complete, error and a client disconnect before or during the body | Library knowledge | same, disconnect cases | End from `response.beforeCommit` plus the flow's end; `end` is idempotent already |
| P4 | Starting and ending spans on an event loop passes BlockHound after warm-up. The known risk is `BatchSpanProcessor.addSpan`: `signal.offer` on a one-slot `ArrayBlockingQueue` takes a lock that can park under contention | Source | `TracingBlockHoundTest` | A named allowance for `BatchSpanProcessor$Worker.addSpan`, as for the SCRAM nonce: the lock guards one array slot. If something else blocks, hand ended spans to the processor on one daemon thread |
| P5 | Turning `HttpExporter`'s logger off removes every ERROR of an export failure | Source | `ExporterFailureTest` | Turn `io.opentelemetry` off and keep our WARN |
| P6 | `testFixtures` of `gateway-infra` can use `internal` members of its main | Library knowledge | Step 1 compiles `RecordingTracing` | A public `OtelTracing.recording(...)` factory in main that takes no OpenTelemetry type |
| P7 | With `alwaysOff` the span context has a fresh valid trace ID | Source of `SdkSpanBuilder` | `OtelTracingTest` | Generate the ID in the adapter |
| P8 | `close()` returns within `shutdown-timeout` against a hung collector, and after the web server stopped | Library knowledge | `ExporterFailureTest` | Close on a daemon thread and join with the timeout |
| P9 | A cold flow cancelled before its first request never runs its body | Library knowledge | `ChatCompletionServiceStreamTest` and `ServerSpanDecoratorTest` | Nothing changes: a flow that starts also reaches its `finally` |
| P10 | `BEST_MATCHING_PATTERN_ATTRIBUTE` holds the full pattern for `coRouter` routes, prefixes included, and is absent on a 405 | Source of `RouterFunctionMapping` | `TraceTreeTest` | Set the route in each `*Routes` handler |
| P11 | Uncompressed OTLP protobuf holds each string verbatim, so a byte search sees a canary | Protobuf encoding; the exporter's default is no compression | The receiver test finds the request ID first | Search `InMemorySpanExporter` data instead |
| P12 | The two artifacts add no Micrometer registry and trigger no Boot autoconfiguration | Boot's BOM and module list | `TracingClasspathTest`: no `OtlpMeterRegistry` or `micrometer.tracing` class loads | Exclude the module |

## 9. Success metrics

- Trace completeness at ratio 1.0: 2000 requests give 2000 server spans in `TracingBlockHoundTest`'s in-memory variant; none lost or doubled.
- Added latency: smoke compares p50 of 200 calls with tracing on and off. No number is claimed before it is measured; OPS-01 judges it against the 15 ms budget.
- Leaks: 0 canaries in exported bytes.
- Collector outage: 0 ERROR lines, 0 changed statuses.

## 10. ADRs (local)

The trust boundary, the explicit trace and the rule that core holds no telemetry library bind later items: [ADR-023](../DECISIONS.md#adr-023).

### ADR-OBS-01-001: The trace is a core port with typed facts, passed as a parameter
- **Context:** The span of a model call must wrap retries, fallback and a cold stream, all of which live in core services. RL-01, CACHE-01 and GRD-01 add stages beside them. ARCH-1 forbids the OpenTelemetry SDK in core and is silent on its API and on Micrometer. ADR-FND-04-003 rejected an ambient context element in core and expected OBS-01 to bring Micrometer context propagation.
- **Options considered:**
  - A) The OpenTelemetry API in core. It is made for this, and has no SDK. Rejected: attribute names and free-text values would spread over every stage, so the leak rule would depend on review; and the parent would be a thread-local that a coroutine loses at a suspension.
  - B) Decorators over the ports, in the app or infra; core untouched. Rejected: a decorator of `ChatModelPort` sees no estimated usage or stream outcome and would sit inside RTE-02's retries, so the span would cover one attempt.
  - C) Micrometer `Observation` in core. Rejected: string-valued attributes, metrics as a side effect that belong to OBS-02, and ambient parents.
  - D) A core port that takes sealed facts, with the parent carried by an ambient coroutine element. Rejected: a `withContext` around an emission breaks the flow invariant, and core would depend on an invisible value.
  - E) The same port, the trace passed as a parameter like `RequestId`.
- **Decision:** E. ARCH-1 and `checkCoreClasspath` replace the two OpenTelemetry entries with `io.opentelemetry` and add `io.micrometer`. No automatic context propagation is enabled.
- **Consequences:** One more parameter on three methods. A stage cannot put free text on a span, because no type carries it. Reactor operator callbacks still log with no IDs, as today. Buys: a boundary kept, tests with a plain fake, no per-operator cost on every chunk, and one small recipe per stage. This replaces the expectation in ADR-FND-04-003, which has a dated revision.
- **Date:** 2026-12-28

### ADR-OBS-01-002: The SDK is wired by hand, without Boot's tracing modules
- **Context:** Boot 4.1.2 offers `spring-boot-starter-opentelemetry`: a Micrometer bridge, the OTLP exporter, and an OTLP metrics registry that is OBS-02's to decide.
- **Options considered:**
  - A) The starter. Rejected: it exports metrics, and its bridge turns every `Observation` into a span, Spring's server observation with the raw path among them, and any library that adds one later.
  - B) `spring-boot-micrometer-tracing-opentelemetry` and the exporter, with a predicate and a custom convention to filter observations. Rejected: a denylist of leaks, kept up to date at each upgrade; string attributes; defaults to undo (ratio 0.1, the caller's sampled flag, B3, baggage).
  - C) `opentelemetry-sdk` and `opentelemetry-exporter-otlp`, about 80 lines of wiring in one adapter.
- **Decision:** C.
- **Consequences:** Only spans we name exist. Our own properties replace `management.tracing.*`, and we follow the SDK's API at upgrades. `ReportingSpanExporter` reads the HTTP status from `io.opentelemetry.exporter.internal.FailedExportException`, an internal class with no compatibility promise, because the public result carries only a `Throwable`. An upgrade must check that the class exists, that `HttpExportException.getResponse()` still gives the status, and that a refused connection still has its `IOException` as the cause. `ReportingSpanExporterTest` pins all three against the real exporter ("the real exporter's results still give the status and the cause"). If it goes, the WARN names the exception class alone. OBS-02 stays free to use Micrometer for metrics; exemplars would then need a small bridge. Buys: an allowlist instead of a denylist, and fewer moving parts.
- **Date:** 2026-12-28

### ADR-OBS-01-003: The server span wraps the HttpHandler
- **Context:** The span must see the status the error mapper writes, an unknown route and a cancel. The mapper runs outside every filter, and `RequestContextWebFilter` already has the highest precedence.
- **Options considered:**
  - A) A `WebFilter`. Rejected: it ends before the mapper writes, so every error has the wrong status.
  - B) Spring's own server observation. Rejected with ADR-OBS-01-002.
  - C) An `HttpHandlerDecoratorFactory`, the hook Spring documents for observing "the result of the entire chain".
- **Decision:** C. The span reaches the first filter through the Reactor context, which that filter alone reads. `/actuator/**` is skipped by `PathPattern`, as `AuthWebFilter` matches.
- **Consequences:** Route, team and code are written on a per-request holder while the request runs and read at the end. Embedding replies are timed to their last byte, since the paced write is inside. Buys: one begin and one end for every request.
- **Date:** 2026-12-28

### ADR-OBS-01-004: The stream span ends from StreamSummary, and time to first chunk means output
- **Context:** The handler returns before the provider is called, and four endings meet in one `finally`. The convention wants the time to the first chunk with output; OpenAI's first chunk has only a role.
- **Options considered:**
  - A) Span around the response body in the app. Rejected: it sees frames and signals, not usage or outcome, and a disconnect can look like a normal end.
  - B) Flow operators `onStart` and `onCompletion` around `events`. Rejected: a second end point beside `onEnd`, and operators change prefetch and cancellation order that existing stream tests pin.
  - C) Begin and end inside the service's flow, from the summary; time to first chunk at the first non-empty content or tool-call text.
  - D) As C, timing the `Started` event. Rejected: v0.1.0 says an empty start event is not a chunk.
- **Decision:** C, with four new fields on `StreamSummary` for COST-02 and OBS-02 as well.
- **Consequences:** `StreamTally` keeps one reason per choice and one time mark, no text. The log's `ttftMs` measures something else and keeps its name. Buys: exactly one end by construction.
- **Date:** 2026-12-28

### ADR-OBS-01-005: Record every trace by default, export in batches, never at ERROR
- **Context:** Boot's default ratio is 0.1. A model call takes seconds and costs money, so there are few traces and each is worth keeping. An exporter that logs at ERROR would hide real errors and break tests that count them.
- **Options considered:**
  - A) Ratio 0.1. Rejected: nine of ten reported request IDs would have no trace.
  - B) Ratio 1.0 with the SDK's logging. Rejected: a collector outage is an ERROR with a stack trace.
  - C) Ratio 1.0, a bounded queue, our own throttled WARN, a setting to lower it.
- **Decision:** C. Keeping only errors or slow traces is the collector's job (tail sampling).
- **Consequences:** At most three spans a request until later stages exist; under a sustained overload the queue drops spans silently until OBS-02 counts them. At a ratio below 1 a logged `traceId` may have no trace. Buys: the request path never waits on telemetry.
- **Date:** 2026-12-28

### ADR-OBS-01-006: Pin GenAI conventions v0.1.0 and write the names ourselves
- **Context:** Every `gen_ai.*` attribute is in Development status, and names changed in v0.1.0 (`cache_creation` became `cache_write`).
- **Options considered:**
  - A) The incubating semconv artifact. Rejected: its version moves with the library and may lag the GenAI repository.
  - B) Follow `main`. Rejected: a dashboard would break with no change here.
  - C) Constants in one file, with the tag beside them.
- **Decision:** C, tag `v0.1.0`. Gateway attributes use `llmgw.`. An upgrade changes the one file, this ADR and the OBS-02 queries together.
- **Consequences:** `gen_ai.response.cached`, present only on `main`, is not available to CACHE-01 unless it moves the pin. Section 5 lists what we omit. Buys: one diff per upgrade.
- **Date:** 2026-12-28

### ADR-OBS-01-007: Leaks are checked on exported bytes, with no collector container
- **Context:** Today's canary tests read logs and bodies. A leak into a span would pass them all.
- **Options considered:**
  - A) Assert on in-memory span data only. Rejected as the only check: it misses the resource and whatever the exporter adds.
  - B) A collector or Jaeger container in `test-support`. Rejected: a new image to keep equal to compose, to prove a product we do not write; the smoke run proves the real path.
  - C) A JDK `HttpServer` as the OTLP receiver, searching raw bytes.
- **Decision:** C for leaks, in-memory data for structure, smoke for the real collector and Jaeger.
- **Consequences:** The leak tests need no Docker, so they run in `test`. Buys: the check covers what leaves the process.
- **Date:** 2026-12-28

## 11. Log

Append-only, newest at the bottom. Every session on this item ends with an entry.

### 2026-12-28: Plan
- **Who:** gateway-architect
- **Done:** This spec, ADR-023, the pattern `explicit-trace-with-typed-stage-facts`, a revision of ADR-FND-04-003 and of `request-context-coroutine-element`. Two studies (code map, public research) were the input; the decorator hook, the sampler path, the batch processor and the exporter's logging were read again in the source of the pinned versions.
- **Decisions:** ADR-OBS-01-001 to -007, ADR-023.
- **Next:** Step 1, the spikes. Nothing in the claims table has been run.

### 2026-12-28: Implementation started
- **Who:** orchestrator (`feature-loop`)
- **Done:** Spec reviewed and accepted as written; roadmap row `[~]`.
- **Next:** Step 1, the spikes.

### 2026-12-28: Steps 1 to 9
- **Who:** gateway-implementer
- **Done:** Steps 1 to 9. The core and adapter steps came before the server-span spikes of step 1, and much of the code of steps 2 to 7 was written just before its tests, not test first.
- **Claims:**
  - **P1, P2, P3, P9 true:** `ServerSpanDecoratorTest`, `ChatCompletionServiceStreamTest`. On a close during the body the test asserts `llmgw.cancelled` on the chat span, not `llmgw.client.disconnected`, for the reason in section 5.
  - **P4 false, fallback taken:** the four request loads pass, but 8 threads ending spans together park in `BatchSpanProcessor$Worker.addSpan` (12 655 reports in 2.4 million spans). `SpanQueueBlockHoundIntegration` in `gateway-infra`'s test fixtures allows that one call. `SpanQueueBlockHoundTest` fails without it and passes with it. The production code is unchanged, so an event loop can wait there for that lock.
  - **P5 true** for ERROR lines: `ExporterFailureTest`. `BatchSpanProcessor` also warns on each batch it drops, by its source, so its logger is off too.
  - **P6, P7, P8, P11, P12 true:** `RecordingTracing`, `OtelTracingTest`, `ExporterFailureTest`, `SpanNoLeakTest`, `TracingClasspathTest`.
  - **P10 half true:** the pattern is full, prefixes included, but it is present on a 405, since each `*Routes` ends in a `path(...)` that raises it. The span is `GET /v1/chat/completions`. It is a template, so nothing leaks and no fallback was needed.
- **Deviations:** `opentelemetry-exporter-common` is a direct dependency of `gateway-infra`, for the status in `FailedExportException`; it was already on the runtime classpath. `logback-classic` and `blockhound` are test-only there. `error.type` is the status when a 5xx has no code. `/actuator;k=…` has no span, as it matches `/actuator/**`.
- **Gates:** `integrationTest` had 547 of 549 pass. The 2 failures are `SharedRedpandaTest`: the session's network refused `docker.redpanda.com`. `koverVerify` ran without `:test-support:integrationTest` for that reason.
- **Next:** Step 10. `SharedRedpandaTest` needs a run where the image can be pulled.

### 2026-12-28: Review findings fixed
- **Who:** gateway-implementer
- **Done:** The 3 bugs of the review ([silenced-batch-processor-logger-hides-dropped-spans](../knowledge/bugs/silenced-batch-processor-logger-hides-dropped-spans.md), [reporting-span-exporter-logs-every-flap-of-the-collector](../knowledge/bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md), [span-no-leak-test-never-sends-the-admin-key](../knowledge/bugs/span-no-leak-test-never-sends-the-admin-key.md)). Both test `application.properties` blank the endpoint. `TracingBlockHoundTest` waits for a failed export. `SafeLabel` refuses a key prefix after any boundary. A dependency that does not link costs spans, not the request. ADR-OBS-01-002 records the internal `FailedExportException`. `tools/smoke/tracing.sh` is written.
- **Decisions:** Queue drops stay uncounted, and the WARN says so: the exact number needs the queue's size, which is OBS-02's. The rule for what tracing absorbs is a list (`Survivable.kt`), so an `Error` of an unknown kind propagates.
- **Gates:** `./gradlew build detektTestFixtures` as one command: 2344 unit and 549 integration tests, 0 failed. `SharedRedpandaTest` now runs. Two earlier full builds failed on `AnthropicBlockHoundIntegrationTest`; the one stack caught points at Netty's allocator ([gotcha](../knowledge/gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines.md)). That test is unchanged and can fail again.
- **Not run:** `tools/smoke/tracing.sh` against live apps. Scenarios 1 to 5 were checked against a stub, and the format of Jaeger's replies against a throwaway Jaeger 2.22.0; scenario 6 has not run at all.
- **Next:** Step 10.

### 2026-12-28: Smoke, docs, done
- **Who:** orchestrator (`feature-loop`), with gateway-tester
- **Done:** Step 10. Smoke [pass-with-findings](../knowledge/runs/2026-12-28-smoke-tracing.md): `tracing.sh` 43 PASS with the collector outage, regression scripts 0 FAIL, 0 canaries in the logs and in 868 traces, added p50 inside the noise, shutdown 2.8 s longer with the collector stopped (limit 3 s).
- **Decisions:** The three low findings are documented, not fixed: no `llmgw.client.disconnected` on a mid-stream close; spans lost at shutdown mostly unreported; a stopped collector reported as a timeout class. The last two are OBS-04.
- **Next:** Nothing. The flaky `AnthropicBlockHoundIntegrationTest` is FND-07.
