---
id: patterns/catalog-snapshot-for-a-non-suspending-read
type: pattern
title: Small operator-managed data held whole in one immutable snapshot, so it can be read where nothing may suspend
status: active
tags: [caching, coroutines, postgres, startup, resilience]
related: [systems/cost, systems/rate-limiting, patterns/port-fake-proved-by-a-shared-contract-test, bugs/price-add-gives-500-after-storing-the-row, gotchas/blockhound-does-not-watch-dispatchers-default]
created: 2026-12-28
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceBook.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceCatalog.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceAdminService.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceCatalogRefresher.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/SnapshotRefresher.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/team/TeamSettingsBook.kt
---

## Summary

Some data is small, changed by an operator and needed where nothing may suspend, such as the end of a stream. Hold all of it in one immutable object behind a `@Volatile` reference, load it before the server accepts requests, and replace it on an interval and after a local write.

## Details

- **Snapshot** (`PriceCatalog`): built once from all rows, indexed for the lookup, never changed. A reader takes the reference once and sees one consistent version.
- **Holder** (`PriceBook.kt:20`): `refresh()` loads and publishes under one `Mutex`. Without it, a periodic load that began before an insert could publish after the load that followed the insert, and hide the new row.
- **Failure:** a failed refresh keeps the last object, with no maximum age. Before the first load the reference is null, a state the reader must handle (`CATALOG_NOT_LOADED`).
- **First load** (`SnapshotRefresher.kt:34`): in `SmartInitializingSingleton`, so before the server accepts requests, with a deadline after which the start goes on.
- **Loop:** one coroutine in a scope the bean owns and cancels in `destroy()`. An exception is logged and the loop goes on; one line per change of state, not one per interval.
- **Local write** (`PriceAdminService.kt:35`): store, then `refresh()`. The refresh's failure is not the write's.
- **Time in the data:** each row has its start and the lookup compares instants, so a scheduled change needs no refresh and holds at the same moment on every replica that has the row.

RTE-01's route table is the next candidate.

## Why

- Over a cache per key (Caffeine, as for team keys): a miss suspends, and in an outage a key not seen lately has no answer.
- Over Postgres `LISTEN/NOTIFY`: no held connection and no reconnect path. The price is a lag of one interval on other replicas.
- Decided in ADR-COST-01-007 ([COST-01](../../specs/COST-01-price-catalog.md)). An immutable object behind a volatile reference is safe publication under the Java memory model (JLS 17.4.5).

## Gotchas / pitfalls

- Not for data that must be revoked at once, such as keys: every replica but one lags by the interval.
- The whole table is read at each interval, so it must stay small. Nothing enforces that.
- One row that cannot be mapped fails the whole load. Validate at the write.
- Read the reference once per decision. Two reads can see two versions.
- BlockHound does not watch `Dispatchers.Default`, so test the load on `Schedulers.parallel()` ([gotcha](../gotchas/blockhound-does-not-watch-dispatchers-default.md)).

## Revision (2026-12-28)

RL-01 is the second use: `TeamSettingsBook` holds the limits of the teams that have any, read before each call and at the end of a stream. The loop moved out of `PriceCatalogRefresher` into `SnapshotRefresher`, which takes a `Snapshot(name, missing, refresh)`; a new snapshot is one bean of it. Its empty state is an empty map, not null, so before the first load only the configured defaults apply (ADR-RL-01-006, [RL-01](../../specs/RL-01-team-rate-limits.md)).

## Revision (2026-12-29)

CACHE-01 adds a team's cache lifetime to `TeamSettingsBook`: one more column in the same load, not a second snapshot. Because a failed refresh keeps the last object with no age limit, a replica cut off from Postgres goes on with a setting that was turned off elsewhere. Deleting a team's cached replies for good has to wait for it ([caching](../systems/caching.md#deleting-a-teams-data)).
