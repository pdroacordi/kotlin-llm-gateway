---
id: bugs/usage-events-lost-after-close-are-not-all-logged
type: bug
title: Usage events that arrive after close() are counted, but only the first is logged
status: active
severity: medium
tags: [cost, ledger, shutdown, logging]
related: [bugs/reporting-span-exporter-logs-every-flap-of-the-collector]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/BufferedUsageSink.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LossCounter.kt
  - gateway-infra/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/BufferedUsageSinkTest.kt
---

## Summary

After `BufferedUsageSink.close()` a recorded event is lost for the reason `closed`. The limit of one line a minute holds back every such loss after the first, and nothing runs later to report the rest, so the log understates the loss. COST-02 section 3 wants every loss but a killed process logged at ERROR.

## Symptom

Found in the COST-02 review with a probe: 50 events recorded after `close()` gave `CLOSED=50` in `stats()` and one line, `Usage events lost: reason=closed lost=1 sinceStart=1`. In production this is a shutdown whose grace period cuts several streams after the sink has closed.

## Root cause

`BufferedUsageSink.record` calls `LossCounter.report()` without `now`. `report` returns while the last line is less than a minute old. The writer, which reports for the other reasons, has ended, and `stop()` made its last `reportLosses(now = true)` before these events came. A second `close()` does report them, but Spring closes a bean once.

## Fix

`BufferedUsageSink.stop` sets `stopping` before it closes the queue. `record` counts a loss first and reads the flag after: it then either reports without the limit, or is counted before the last report of `stop()`. When an `Error` ended the writer the flag is unset, so the limit of one line a minute stays, and `close()` reports the rest.

`LossCounter.report` repeats until every loss is in a line or the limit holds it back. A line claims its losses with one `compareAndSet` on the reported count, so each loss is in the `lost=` of exactly one line, and threads that report together share lines.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-02 commit (Roadmap: COST-02).

## Prevention

`BufferedUsageSinkTest` adds up the `lost=` values of the lines and compares them with `stats()`, reason by reason. Red before the change:

- `every event after close is counted as closed and logged`, 50 events.
- `events recorded by many threads while the sink closes are written or logged as lost`, 8 threads, 20 repetitions: 6 failed in the one run on the old code.

`an error that ends the writer is logged, and no later event is lost in silence` holds the limit: 1 600 events after the `Error` are one line before `close()`. It passed before the change too.
