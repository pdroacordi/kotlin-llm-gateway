---
id: bugs/postgres-deadlock-drops-a-lone-usage-event
type: bug
title: A usage event appended alone is dropped as refused when Postgres reports a deadlock
status: active
severity: low
tags: [cost, ledger, postgres, r2dbc]
related: [gotchas/r2dbc-postgresql-deadlock-is-uncategorized-and-unknown-sqlstates-look-like-an-outage]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/StoreGuard.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LedgerWriter.kt
---

## Summary

SQLSTATE 40P01 asks the client to try again, but `StoreGuard` lets it through as an exception, and `LedgerWriter` reads an exception on a batch of one as a row Postgres refuses. The event is lost, counted as `refused`.

## Symptom

Found in the COST-02 review: with a trigger that raises 40P01, `PostgresUsageLedger.append` threw `UncategorizedR2dbcException`, where 40001, 55P03 and 57014 gave `Failed(UsageLedgerUnavailable)`. A real deadlock was not produced: it needs another session, such as maintenance on the table. A batch of several events is safe, because the one-by-one appends try each again.

## Root cause

`StoreGuard.guarded` maps `TransientDataAccessException` and `NonTransientDataAccessResourceException`. Spring gives 40P01 neither type (see the gotcha). `LedgerWriter.store` then calls `refuse` for a single event.

## Fix

`StoreGuard` treats an `UncategorizedR2dbcException` whose driver failure is an `R2dbcTransientException` as an outage, so `LedgerWriter` tries the event again. Any other uncategorized exception is rethrown.

The team and price stores share the guard: a deadlock there is now their `Unavailable`, a 503, where it was a 500. Each write is one statement, which Postgres has rolled back, so nothing is stored and a retry is safe.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-02 commit (Roadmap: COST-02).

## Prevention

Triggers that raise a chosen SQLSTATE on insert (`TestPostgres.raising`):

- `PostgresUsageLedgerFailureIntegrationTest`: 40P01, 40001 and 40000 give `Unavailable`; 23514, 42501 and 22021 stay exceptions. The 40P01 case was red before the change.
- `PostgresTeamStoreFailureIntegrationTest` and `PostgresPriceStoreFailureIntegrationTest`, `a deadlock on an insert gives Unavailable, stores nothing, and the retry works`: red without the new branch.

A real deadlock between two sessions is not tested.
