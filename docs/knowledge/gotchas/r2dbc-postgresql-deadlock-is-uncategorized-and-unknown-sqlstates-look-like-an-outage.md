---
id: gotchas/r2dbc-postgresql-deadlock-is-uncategorized-and-unknown-sqlstates-look-like-an-outage
type: gotcha
title: r2dbc-postgresql and Spring give a deadlock no transient type, and give most other SQLSTATEs the type of an outage
status: active
tags: [postgres, r2dbc, spring, errors]
related: [bugs/postgres-deadlock-drops-a-lone-usage-event]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/StoreGuard.kt
---

## Summary

With r2dbc-postgresql 1.1.3 and Spring 7.0.10, 40P01 (deadlock) surfaces as `UncategorizedR2dbcException`, not as a transient failure. Every SQLSTATE class the driver does not list becomes a resource failure, the type an outage has.

## Details

Observed by raising each SQLSTATE from a trigger on `usage_ledger` and appending through `StoreGuard`:

| SQLSTATE | Result |
|---|---|
| 40P01 | `UncategorizedR2dbcException` |
| 40001 | outage |
| 25006, 53100, 53200, 54000, 55P03, 57014, 0A000, P0001, XX000, XX001 | outage |
| 42501 | `PermissionDeniedDataAccessException` |
| 22021, 26000, 42P01 | `BadSqlGrammarException` |
| 23514 | `DataIntegrityViolationException` |

The driver's `ExceptionFactory` (read as bytecode) names 40000 and 40001 as rollbacks and turns the rest of class 40 into a plain transient exception. Its default for a class it does not know is `PostgresqlNonTransientResourceException`.

## How to handle it

Do not infer "retry" or "bad row" from the Spring type alone. A caller that retries an outage without end also retries a row that always raises XX000 or P0001, and everything queued behind it waits. Check the SQLSTATE where the difference matters.
