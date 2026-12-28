---
id: bugs/silenced-batch-processor-logger-hides-dropped-spans
type: bug
title: With the BatchSpanProcessor logger off, a full queue and an Error in the exporter lose spans with no log line
status: active
severity: medium
tags: [tracing, logging, opentelemetry]
related: [bugs/reporting-span-exporter-logs-every-flap-of-the-collector]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/main/resources/application.yaml
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/ReportingSpanExporter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/Survivable.kt
---

## Summary

`application.yaml` turns off the logger of the SDK's `BatchSpanProcessor`. `ReportingSpanExporter` replaces only what `HttpExporter` logged, so two losses that the processor alone reports become silent.

## Symptom

Found in the OBS-01 review from the code and the bytecode of `opentelemetry-sdk-trace` 1.62.0, not run.

- **Full queue:** a collector that succeeds slowly drops spans past 2048 queued, with no line. ADR-OBS-01-005 accepts this until OBS-02. In an outage the WARN's "spans lost since the last success" also leaves these spans out, so the number is too low and nothing says so.
- **An `Error` from the exporter** (a `LinkageError` after a dependency upgrade): every batch is lost, with no line at all. No ADR covers this.

## Root cause

`BatchSpanProcessor$Worker.exportCurrentBatch` logs both at WARNING through the silenced logger: "dropped N span(s) since the last export because the queue is full", and "Exporter threw an Exception" for any `Throwable` that is not fatal. `ReportingSpanExporter.export` catches `Exception` only (`ReportingSpanExporter.kt:31`).

## Fix

`ReportingSpanExporter.export` now turns a `Throwable` that `Survivable.kt` admits (an `Exception`, `LinkageError`, `ServiceConfigurationError` or `AssertionError`) into the throttled WARN. Any other `Error` still propagates: the JVM's own, and BlockHound's. `OtelTracing.orElse` uses the same rule, and its fallback trace ID no longer needs the SDK.

Queue drops are still not counted, and ADR-OBS-01-005 keeps them silent until OBS-02. The WARN and the INFO now end in "queue drops not counted", so the number no longer claims to be all.

The Symptom and Root cause lines describe the code before the fix. Commit: the OBS-01 commit (Roadmap: OBS-01).

## Prevention

When a library's logger is turned off, list each message it can write and name what replaces it. Not added to a checklist.

Tests: `ReportingSpanExporterTest` "a dependency that does not link is an outage, named by its class" and "a fatal error and one of an unknown kind, as BlockHound's is, propagate"; `OtelTracingTest` has the same pair for `begin`. The first of each was red before the change.
