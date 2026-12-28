---
id: bugs/stream-usage-event-lost-when-the-span-end-throws
type: bug
title: A chat stream leaves no usage event when ending its span throws
status: active
severity: low
tags: [cost, streaming, tracing]
related: [systems/observability]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ChatCompletionService.kt
  - gateway-core/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ChatCompletionServiceStreamTest.kt
---

## Summary

`ChatCompletionService.stream` ends the span before it meters the call. A `StageSpan.end` that throws skips both `meter.streamed` and `onEnd`, so a billed stream has no ledger row and no loss is counted.

## Symptom

Found in the COST-02 review with a probe: a trace whose `StageSpan` throws, over a completed stream, left no event in `RecordingUsageSink`. The same trace over `complete` leaves one, because the meter runs inside the stage there.

## Root cause

In the `finally` of `stream`, `span.end(stageResult(summary))` comes before `meter.streamed(metered, summary)` with nothing between them that survives an exception. The impact is small today: `OtelTracing` swallows every survivable defect, so only a fatal `Error` or another tracer gets here.

## Fix

`stream` calls `meter.streamed` first, then `span.end`, and runs `onEnd` in a `finally` around the span's end. The exception still propagates.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-02 commit (Roadmap: COST-02).

## Prevention

`ChatCompletionServiceStreamTest`, `a span that fails to end loses neither the event nor onEnd`: the broken trace of `ChatCompletionServiceTest` over a completed stream. Red before the change.
