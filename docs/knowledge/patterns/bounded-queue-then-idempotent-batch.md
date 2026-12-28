---
id: patterns/bounded-queue-then-idempotent-batch
type: pattern
title: Records a request must not wait for go through a bounded in-memory queue to one writer, which inserts idempotent batches and counts every loss
status: active
tags: [coroutines, postgres, resilience, idempotency, shutdown]
related: [systems/cost, bugs/usage-events-lost-after-close-are-not-all-logged, bugs/postgres-deadlock-drops-a-lone-usage-event, bugs/reporting-span-exporter-logs-every-flap-of-the-collector, gotchas/blockhound-does-not-watch-dispatchers-default, gotchas/r2dbc-postgresql-deadlock-is-uncategorized-and-unknown-sqlstates-look-like-an-outage]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/BufferedUsageSink.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LedgerWriter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LossCounter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/SinkCounts.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/UsageRows.kt
---

## Summary

A record must be stored for each request, and the request must neither wait for the store nor fail with it. The request puts it in a bounded queue. One coroutine writes batches, retries an outage for as long as it lasts, and relies on a unique key so a repeated write changes nothing.

## Details

- **Port** (`UsageSink`): `record` does not suspend, block or throw, so it can run on an event loop and in the `finally` of a cancelled coroutine.
- **Queue** (`BufferedUsageSink.kt:32`): a `Channel` of fixed capacity and `trySend`. When it is full the new record is dropped and counted.
- **Batches with no timer** (`LedgerWriter.kt:19`): wait for one record, take what else is queued up to a maximum, write. A lone record is written at once; batches form while a write is in flight.
- **Key:** `INSERT ... ON CONFLICT DO NOTHING` on a key the producer made. A write that timed out may have committed, so the retry has to be harmless.
- **One SQL text:** one array per column through `unnest`, whatever the batch size (`UsageRows.kt`).
- **Two kinds of failure.** An outage is a value (`StoreResult.Failed`): keep the batch, pause 100 ms doubling to 5 s, try again. An exception is a refused row or a bug: write the batch one record at a time and drop only what fails alone.
- **Losses:** one counter per reason, and one ERROR a minute per reason that says how many. A success does not reset the limit. From `close()` on there is no limit.
- **Stop:** set the stopping flag, close the queue, let the writer finish for at most a deadline, then cancel it and count the rest. Build the sink from its store, so Spring closes the sink first.
- **Check:** at rest, recorded = written + duplicates + waiting + lost. `BufferedUsageSinkTest` asserts it on virtual time.

## Why

- Over an awaited insert: no latency on the request, and an outage of the store does not reach the client.
- Over a broker or an outbox: no second system or table to run. The price is that a killed process loses the queue. Compared in ADR-COST-02-001 ([COST-02](../../specs/COST-02-usage-ledger.md)), which cites the Kafka design page, the outbox pattern and LiteLLM's batched spend log.
- `Channel.trySend` never suspends and never throws (kotlinx.coroutines documentation).

## Gotchas / pitfalls

- Not for a record that must not be lost, or that must be atomic with a business row: use a transaction or an outbox.
- Size the queue by the longest outage that still lets new requests in. Here auth refuses new calls about 30 s into a full Postgres outage.
- Decide what counts as an outage by SQLSTATE where it matters: a deadlock looked like a bad row ([bug](../bugs/postgres-deadlock-drops-a-lone-usage-event.md)), and a row that always raises an unknown SQLSTATE is retried without end.
- A `CancellationException` that is not the writer's own must not end the writer in silence. Call `ensureActive()`, then treat it as a failure.
- Count a record as waiting before `trySend`, or the writer can settle it first.
- BlockHound does not watch `Dispatchers.Default`, so test the writer on `Schedulers.parallel()` ([gotcha](../gotchas/blockhound-does-not-watch-dispatchers-default.md)).
