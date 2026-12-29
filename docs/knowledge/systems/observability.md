---
id: systems/observability
type: system
title: Observability: one trace per request, typed stage facts in core, one OpenTelemetry adapter that exports OTLP and fails open
status: active
tags: [tracing, opentelemetry, genai, otlp, logging, leaks, blockhound, coroutines]
related: [patterns/explicit-trace-with-typed-stage-facts, patterns/request-context-coroutine-element, patterns/cold-event-flow-commits-at-first-frame, patterns/one-error-funnel, systems/request-context-and-errors, systems/provider-adapters, systems/auth-and-teams, systems/rate-limiting, systems/caching, systems/local-stack, bugs/silenced-batch-processor-logger-hides-dropped-spans, bugs/reporting-span-exporter-logs-every-flap-of-the-collector, bugs/span-no-leak-test-never-sends-the-admin-key, gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines, gotchas/reactor-netty-close-completes-the-write-mono-normally, gotchas/jaeger-2-22-legacy-search-api-404-breaks-grafana-health]
created: 2026-12-28
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/trace/RequestTracer.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/trace/Stage.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/trace/StageResult.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ChatCompletionService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/StreamTally.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/embedding/EmbeddingService.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/OtelTracing.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/SpanMapping.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/OwnStageMapping.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/Attributes.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/SafeLabel.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/ReportingSpanExporter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/Survivable.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/trace/ServerSpan.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/trace/ServerSpanDecorator.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/TracingConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/TracingProperties.kt
  - gateway-app/src/main/resources/application.yaml
  - tools/smoke/tracing.sh
---

## Summary

Every request that reaches WebFlux, `/actuator/**` excepted, is one trace: a server span, and under it a span per pipeline stage. A model call's span has the provider, model, tokens, finish reasons and time to first chunk under the names of the OpenTelemetry GenAI conventions v0.1.0. Spans go over OTLP/HTTP to a collector, and the trace ID is in the log beside the request ID. Only tracing is built (OBS-01): metrics are OBS-02, structured logs and opt-in content OBS-03.

## Contract (never break)

1. Spans follow the OpenTelemetry GenAI conventions. No span holds prompt, completion, tool or embedding text, a key, a path, a query, an exception or provider message, or `x-client-request-id`. There is no opt-in yet (OBS-03). `SpanNoLeakTest`, `PathSpanNoLeakTest` and `SpanNoLeakIntegrationTest` search the exported bytes.
2. Core reports typed facts and uses no telemetry library: `io.opentelemetry` and `io.micrometer` are forbidden there. ARCH-1 (fixture `arch-1-core-imports-telemetry`), `checkCoreClasspath`.
3. Span names and attribute names exist only in `gateway-infra`'s `.otel`, and no public signature there has an OpenTelemetry type. A client's or provider's string reaches a span only through `SafeLabel`. `SpanMappingTest` compares whole attribute maps, so an extra attribute fails.
4. The trace is a parameter with no default, never a thread-local. A caller's `traceparent` becomes a span link, never a parent or a sampling decision; `tracestate`, `baggage` and B3 are not read; no trace header reaches a provider (ADR-023). `OtelTracingTest`, `ServerSpanDecoratorTest`, `TraceEndToEndTest`.
5. Tracing fails open: an outage or a defect costs spans, never a status, and is never an ERROR line. `ExporterFailureTest`, `OtelTracingTest`.
6. A span ends once, and the first `end` wins. A stream's span ends in the flow's `finally`, after `CallMeter` has recorded the usage event and before `onEnd`, which runs even if the span's end throws ([bug](../bugs/stream-usage-event-lost-when-the-span-end-throws.md)). `StageHelperTest`, `OtelTracingTest`, `ChatCompletionServiceStreamTest`.
7. No Micrometer tracing bridge or OTLP metrics registry is on the classpath, so only spans we name exist. `TracingClasspathTest`.
8. `traceId` is on every log line of a request that has `requestId`, the mapper's included, with export off too. `TraceLogCorrelationTest`, `UntracedLogCorrelationTest`.

## How it works

- **Core port** (`core/trace`). `RequestTracer.begin` gives a `ServerTrace`, which is a `RequestTrace`. `RequestTrace.begin(stage)` gives a `StageSpan`, ended with a `StageResult`: an `Ending` (`Passed`, `Failed(status, code)`, `Cancelled`, `Crashed`) and, for a model call, a `Generation`, for `rate_limit` the `Admission`, or for `cache_lookup` the `CacheFinding`. A `suspend` stage uses the inline helper `trace.stage(Stage.X, ::toResult) { ... }` (`RequestTracer.kt:64`), which records a cancellation or a bug and catches neither. `Untraced` is for code outside a request, such as a unit test.
- **Server span** (`ServerSpanDecorator.kt:15`). An `HttpHandlerDecoratorFactory`, outside the filters and the error mapper, so it sees the final status, a 404 and a cancel (ADR-OBS-01-003). It begins on subscription and ends in `doFinally`. It puts a `ServerSpan` in the Reactor context, which `RequestContextWebFilter` alone reads and puts on `RequestContext`. `ServerSpan` collects what the request learns: request ID and exchange (filter), team (`AuthWebFilter`), error code (the mapper, and `ChatHandler.end` for a stream that fails after a 200).
- **Stages.** `AuthWebFilter` wraps `authenticate` and `check`, not the chain. `RateLimitWebFilter` wraps `admit`, and only for a team that has a limit. `ResponseCache` wraps the read of the store, and only when it is asked: not for a team with the cache off, nor on a bypass. `ChatCompletionService` and `EmbeddingService` wrap the port call. A stream's span opens inside the cold flow, after `resolve` and before `port.stream` (`ChatCompletionService.kt:129`), so a client that leaves before the body is subscribed leaves no model-call span.
- **Adapter** (`OtelTracing.kt:68`). The SDK, wired by hand (ADR-OBS-01-002). The parent is held by the span object. Attributes are written at the end, so a refused model name is never written first. `BatchSpanProcessor` queues ended spans and a daemon thread POSTs them as protobuf.
- **Start and stop** (`TracingConfiguration.kt:16`). `warmUp()` runs every stage and ending through throwaway tracers before the server accepts requests, so no class or service provider loads on an event loop. Spring calls `close()`, which flushes.

| Request | Spans |
|---|---|
| Chat, stream or not | server, `auth`, `chat {model}` |
| Non-stream chat of a team with the cache on: miss, hit | server, `auth`, `cache_lookup`, `chat {model}`; server, `auth`, `cache_lookup` |
| Embeddings | server, `auth`, `embeddings {model}` |
| Any `/v1` request of a team that has a limit | the row that applies, plus `rate_limit` after `auth` |
| Refused by the rate limit | server, `auth`, `rate_limit` |
| Admin | server, `auth` |
| Under `/v1` or `/admin`: a 401, a 503 from the team store, 404, 405, a bad body, embeddings refused by the budget | server, `auth` |
| No adapter for the model, or a member the adapter refuses | server, `auth`, and the model-call span with `error.type`, with no upstream call |
| Unknown path outside `/v1` and `/admin` | server |
| `/actuator/**`; refused by Netty before WebFlux | none |

| Span | Kind | Attributes |
|---|---|---|
| server, `{method} {route}` | SERVER | `http.request.method`, `url.scheme`, `http.route`, `http.response.status_code`, `http.response.header.x-request-id`, `llmgw.team.id`, `llmgw.error.code`, `error.type`, `llmgw.client.disconnected` |
| `auth` | INTERNAL | `llmgw.auth.scope` (`team`, `admin`), `llmgw.error.code`, `error.type`, `llmgw.cancelled` |
| `rate_limit` | INTERNAL | `llmgw.rate_limit.outcome` (`allowed`, `refused`, `unchecked`), `llmgw.rate_limit.kind` (`requests`, `tokens`) and `llmgw.error.code` when refused, `error.type`, `llmgw.cancelled` |
| `cache_lookup` | INTERNAL | `llmgw.cache.outcome` (`hit`, `miss`, `expired`, `corrupt`, `unavailable`), `llmgw.cache.age` (s) on a hit, `error.type`, `llmgw.cancelled` |
| `chat {model}`, `embeddings {model}` | CLIENT | `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.usage.input_tokens`, `gen_ai.usage.cache_read.input_tokens` (above 0), `llmgw.usage.estimated`, `llmgw.deployment.id`, `error.type`, `llmgw.cancelled` |
| `chat` only | | `gen_ai.request.stream`, `gen_ai.response.id`, `gen_ai.response.finish_reasons` (`error` for a reason that never arrived), `gen_ai.usage.output_tokens`, `gen_ai.response.time_to_first_chunk` (s) |

- **Names.** The route is the matched pattern. With none the name is the method, so a 401 is `GET` or `POST`: auth refuses before the route is matched. A 405 has its route. An unknown method is `HTTP`, with `http.request.method` `_OTHER`.
- **Status.** `Error` on the server span for a 5xx or a failure after commit, on `auth` for a 5xx or a crash, on `rate_limit` and `cache_lookup` for a crash only, on a model call for any failure. A 4xx leaves the server span and `auth` unset. A refusal leaves `rate_limit` unset because it is the stage working, and `unchecked` because the call goes on; every outcome of `cache_lookup` leaves it unset for that reason. A cancellation is unset, with `llmgw.cancelled` on the stage. No description or exception is recorded. `error.type` is the ADR-015 code; on the server span it is the status when a 5xx has no code.
- **`SafeLabel`** (`SafeLabel.kt:8`): 1 to 128 characters of `A-Z a-z 0-9 . _ : / @ + -`, starting with a letter or digit, with no part that starts with `sk-` or `llmgw_`; anything else is `_other`. On `model_not_found` the model is left out of the name and the attributes. `SpanLimits` cuts every attribute at 256 characters.
- **A cache hit has no `chat` span**, so summing `gen_ai.usage.*` counts only tokens a provider processed. The conventions' `gen_ai.response.cached` is in no release yet, hence `llmgw.cache.outcome` (CACHE-01, claim U9).
- **Tokens.** Provider usage, or the estimate with `llmgw.usage.estimated`. A stream that fails before it starts has none, since an estimate would suggest that the provider worked.
- **Time to first chunk** runs from the port call to the first content or tool-call text, so OpenAI's role-only first chunk does not count. It is not `ttftMs` of the stream log ([glossary](../../GLOSSARY.md)).

## Adding a stage

A stage gets a span when it does I/O or takes a policy decision about the request.

1. Add a failing row to `SpanMappingTest`.
2. Add a `Stage` variant in core, and a field on `StageResult` only if the stage has facts of its own. Facts are numbers, enums and value classes, never a `String` from a client or provider.
3. Add its branches in `SpanMapping` (`kind`, `stageName`, `stage`), with the facts of a stage that calls no provider in `OwnStageMapping`, and its attribute names in `Attributes`. Each `when` is exhaustive, so the build fails without them.
4. Add the stage to `OtelTracing.rehearse`: its list is written by hand, and nothing fails if a stage is missing until a class loads on an event loop.
5. Call `trace.stage(Stage.X, ::toResult) { port.call(...) }`. `toResult` must not throw: its exception would replace the value.

## Failure behaviour

Fails open: no case below changes a response.

- **No endpoint:** nothing is recorded or exported. Each request still gets a trace ID, for the log.
- **Collector down, answering an error or hanging:** the batch is dropped after the exporter's own retries, bounded by `export-timeout`. `ReportingSpanExporter` writes one WARN, `Exporting traces fails`, with the HTTP status or exception class and the spans lost since start, at most every 5 minutes, and one INFO on recovery from an outage it warned about.
- **Queue full (2048 spans):** new spans are dropped, with no line and no count (Known limits).
- **A defect in the mapping or an SDK that does not link:** the span is lost and the request goes on. `OtelTracing` writes a WARN with the class name for the first defect of each thousand. What it absorbs is the list in `Survivable.kt`; any other `Error` propagates, BlockHound's included.
- **Shutdown:** `close()` waits for the flush, at most `shutdown-timeout`.
- **Process killed:** open spans and about the last 1 s of ended ones are lost.
- **Client disconnect:** the server span can end before its stream's span, which is valid. A close during a write can complete it normally ([gotcha](../gotchas/reactor-netty-close-completes-the-write-mono-normally.md)), so `llmgw.client.disconnected` is missing on a mid-stream close (0 of 10 in the [smoke run](../runs/2026-12-28-smoke-tracing.md)); `llmgw.cancelled` on the `chat` span is the reliable sign.

## Known limits

- **Queue drops are not counted.** The logger of `BatchSpanProcessor` is off, because it warns on every batch while the queue is full. The WARN and INFO say `queue drops not counted`. OBS-02 is to count them ([bug](../bugs/silenced-batch-processor-logger-hides-dropped-spans.md)).
- **An internal SDK class.** `ReportingSpanExporter` reads the HTTP status from `io.opentelemetry.exporter.internal.FailedExportException`, which has no compatibility promise. The version comes from Spring Boot's BOM, so a Boot upgrade can move it. `ReportingSpanExporterTest` "the real exporter's results still give the status and the cause" fails if it changes; the fallback is to name the exception class alone.
- **A lock on the request path.** Ending a span calls `BatchSpanProcessor$Worker.addSpan`, whose one-slot queue takes a lock, so event loops that end spans together can park there for a moment. It guards one array slot and is never held across I/O. BlockHound allows that one method, through `SpanQueueBlockHoundIntegration` in `gateway-infra`'s test fixtures; `SpanQueueBlockHoundTest` covers it.
- **Loss at shutdown is mostly silent.** `close()` gives up after `shutdown-timeout` (3 s), before `export-timeout` (5 s) fails the batch, so 9 of 10 shutdowns with a stopped or hung collector logged no WARN (OBS-04).
- **A stopped collector looks slow.** The WARN names `java.io.InterruptedIOException`, a timeout class (OBS-04).
- **Sampling below 1.0:** a logged `traceId` may have no trace.
- **A secret of no known shape in `model`** is recorded if it passes `SafeLabel` and the call does not end in `model_not_found`. Accepted.
- **No spans inside an adapter**, Postgres or the embeddings lane, and none per retry (RTE-02). A ledger append and a token charge have none either: each serves many requests and runs after them. The request ID joins a ledger row to its trace ([cost](cost.md)).

## Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.tracing.otlp-endpoint` | `${LLMGW_OTLP_TRACES_ENDPOINT:}` | Blank turns export off. Else `http` or `https` with a host and a path (`.../v1/traces`), and no user info, query or fragment. `local`: `http://127.0.0.1:${LLMGW_OTLP_HTTP_PORT:4318}/v1/traces` |
| `llmgw.tracing.sampling-ratio` | `1.0` | 0 to 1, the share of traces recorded |
| `llmgw.tracing.export-timeout` | `5s` | Positive, at most 30 s; one export, retries included |
| `llmgw.tracing.shutdown-timeout` | `3s` | Positive, at most 30 s |
| `logging.level.io.opentelemetry.exporter.internal.http.HttpExporter` | `off` | It logs a refused connection at ERROR with a stack trace |
| `logging.level.io.opentelemetry.sdk.trace.export.BatchSpanProcessor` | `off` | Known limits |

`toConfig()` validates at startup and names the property, not the value. Constants in `OtelTracing`: queue 2048 spans, batch 512, export delay 1 s. `service.name` is `spring.application.name`. The SDK's autoconfigure module is not used, so `OTEL_*` variables have no effect. Both test `application.properties` blank the endpoint, so a test cannot reach the dev collector.

## Tests

- `gateway-core`: `StageHelperTest`; the service tests use the `RecordingTrace` fixture.
- `gateway-infra`: `SpanMappingTest`, `SafeLabelTest`, `OtelTracingTest`, `ReportingSpanExporterTest`, `SpanQueueBlockHoundTest`. Its fixture `RecordingTracing` is the real adapter over memory.
- `gateway-app`, no Docker: `TraceTreeTest` (spans per request), `ServerSpanDecoratorTest`, `TraceLogCorrelationTest`, `TracingPropertiesTest`, `ExporterFailureTest`, `TracingBlockHoundTest` (2000 chats, embeddings and streams each, against a failing export), `TraceCompletenessTest` (2000 requests, 2000 server spans), and the leak tests, whose OTLP receiver is in the JVM (`OtlpReceiver`).
- `gateway-app`, `integrationTest`: `TraceEndToEndTest` through both adapters, `SpanNoLeakIntegrationTest`.
- Smoke: `tools/smoke/tracing.sh`, through the real collector to Jaeger. `COLLECTOR_FAULT=1` adds the outage scenario.

## Decisions

- [ADR-023](../../DECISIONS.md#adr-023): the tracing contract and the trust boundary.
- [OBS-01 spec](../../specs/OBS-01-tracing.md), ADR-OBS-01-001 to -007: the core port, the hand-wired SDK, the decorator, the end of a stream span, recording every trace, the pinned conventions, leak checks on exported bytes.

## Gotchas

- An upgrade of the GenAI conventions changes `Attributes.kt`, ADR-OBS-01-006 and the OBS-02 queries together. Every `gen_ai.*` name is in Development status.
- An SDK upgrade can rename the two silenced loggers or `Worker.addSpan`: ERROR lines then come back in an outage (`ExporterFailureTest`), or BlockHound reports the lock (`SpanQueueBlockHoundTest`).
- `url.path` is required by the HTTP conventions and left out on purpose: keys get pasted into paths.
- Jaeger answers an empty search with 404, so 404 means "not yet" ([gotcha](../gotchas/jaeger-2-22-legacy-search-api-404-breaks-grafana-health.md)).
- A BlockHound load test can fail at random on Netty's allocator, with no frame of ours ([gotcha](../gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines.md)).
