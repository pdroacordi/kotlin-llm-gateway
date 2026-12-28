---
id: bugs/reporting-span-exporter-logs-every-flap-of-the-collector
type: bug
title: A collector that fails and recovers in turn gives a WARN and an INFO per cycle, not one WARN per 5 minutes
status: active
severity: low
tags: [tracing, logging, opentelemetry]
related: [bugs/silenced-batch-processor-logger-hides-dropped-spans]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/ReportingSpanExporter.kt
  - gateway-infra/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/ReportingSpanExporterTest.kt
---

## Summary

The 5-minute throttle resets on every success, so it limits a continuous outage and not an intermittent one.

## Symptom

Found by reading in the OBS-01 review, not run. A collector that answers 503 or 429 to some batches (a memory limiter) alternates failure and success. With one export a second that is up to one WARN and one INFO per two exports, against "at most one per 5 minutes" (OBS-01 section 5, Failure model).

## Root cause

`ReportingSpanExporter.succeeded` sets `warnedAt = null` (`ReportingSpanExporter.kt:57`). The next `failed` then finds no earlier warning (`:48`) and logs at once.

## Fix

`ReportingSpanExporter` keeps `warnedAt` across a success and holds in `recoveryIsNews` whether the outage was warned about, so the INFO follows only a WARN. Its count is now of spans lost since start and never resets, so failures inside the 5 minutes show in the next WARN.

The Symptom and Root cause lines describe the code before the fix. Commit: the OBS-01 commit (Roadmap: OBS-01).

## Prevention

`ReportingSpanExporterTest` "a collector that fails and recovers in turn is one WARN and one INFO in 5 minutes, and loses no count": 10 cycles, red before the change with 20 lines instead of 2.
