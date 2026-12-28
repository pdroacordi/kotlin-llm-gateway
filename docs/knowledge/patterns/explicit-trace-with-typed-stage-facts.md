---
id: patterns/explicit-trace-with-typed-stage-facts
type: pattern
title: A request's trace is a parameter, and a stage reports typed facts that one adapter turns into span attributes
status: active
tags: [tracing, opentelemetry, coroutines, hexagonal, leaks]
related: [patterns/request-context-coroutine-element, patterns/cold-event-flow-commits-at-first-frame, patterns/one-error-funnel, systems/observability]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/trace/RequestTracer.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/trace/Stage.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/SpanMapping.kt
---

## Summary

Core receives a `RequestTrace` as it receives a `RequestId`. A stage opens a span with a sealed `Stage` and ends it with a `StageResult`; neither holds an attribute name or free text. One exhaustive `when` in `gateway-infra`'s `.otel` turns them into names, attributes and a status.

## Details

- A `suspend` stage uses the inline helper: `trace.stage(Stage.X, ::toResult) { port.call(...) }`. It ends the span once for a result, a cancellation and a bug, and catches nothing.
- A cold stream begins its span inside the flow and ends it in the `finally` that already builds the once-only summary.
- To add a stage: a failing mapping test row, a `Stage` variant, its mapping branch, the call. Facts are numbers, enums and value classes.
- The adapter's public signatures have no OpenTelemetry type, so no other module can compile against the SDK.

Canonical use: `AuthWebFilter` and `EmbeddingService.embed` for the helper, `ChatCompletionService.stream` for a cold stream. The recipe is in [observability](../systems/observability.md), Adding a stage.

## Why

- A coroutine that suspends loses a thread-local span, and a `withContext` around an emission breaks a flow's invariant. A parameter has neither problem, and costs nothing per Reactor operator.
- The leak rule is a property of the types: a stage has nowhere to put a prompt, a path or an exception message.
- Core tests use a plain recording fake.

## Gotchas / pitfalls

- Never give the trace parameter a default. A forgotten argument would be a silent gap.
- On a client cancel the server span can end before its child. That is valid; do not make one wait for the other.
- A client's or provider's string that must be recorded, such as a model name, goes through the adapter's `SafeLabel`.
