---
id: systems/cost
type: system
title: Cost: an append-only price catalog, an in-memory snapshot, and a pure calculation that gives an exact cost or the reason there is none
status: active
tags: [cost, prices, money, postgres, admin, usage, cache-write, service-tier]
related: [patterns/catalog-snapshot-for-a-non-suspending-read, patterns/port-fake-proved-by-a-shared-contract-test, patterns/one-error-funnel, systems/provider-adapters, systems/auth-and-teams, systems/request-context-and-errors, systems/local-stack, bugs/price-add-gives-500-after-storing-the-row, bugs/price-tier-accepted-that-no-call-or-any-unreadable-call-matches, bugs/team-store-timeout-resumes-on-default-executor, gotchas/blockhound-does-not-watch-dispatchers-default, gotchas/jackson-big-decimal-float-overflow-raises-bare-number-format-exception]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/CallCost.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/CostCalculator.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/ModelPrice.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/Money.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceAdminService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceBook.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceCatalog.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceStorePort.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/BillingDetail.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ServiceTier.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/request/RequestId.kt
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/openai/OpenAiUsageReader.kt
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/anthropic/AnthropicUsageReader.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PostgresPriceStore.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PriceRows.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/StoreGuard.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V2__model_prices.sql
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceHandler.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceRequestReader.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceResponseWriter.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceRoutes.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceCatalogRefresher.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceProperties.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/ProviderNames.kt
  - gateway-app/src/main/resources/application.yaml
  - tools/smoke/prices.sh
  - tools/smoke/seed-prices.sh
---

## Summary

A new deployment has no prices: every call is `NO_PRICE` until an operator enters some, because no vendor price ships in the repository. An operator adds prices under `/admin/v1/prices`, each with the moment it takes effect. `CostCalculator` turns (deployment, usage, request time) into an exact cost, or into the reason there is none, with no I/O. Built: the catalog and the calculator (COST-01). No request path prices a call yet: events, the ledger and response headers are COST-02, budgets COST-03.

## Contract (never break)

1. A call the catalog cannot price correctly is `CallCost.Unpriced` with a reason, never 0, never an exception and never a rate known not to apply. An explicit rate of `"0"` is a price. `CostCalculatorTest`, at least one case per `UnpricedReason`.
2. The price is the row in effect at request time for the exact provider, model and served tier, in the band of the call's input tokens. No alias, pattern or fallback to `standard`. `PriceCatalogTest`.
3. Rates and costs are integer pico-USD, and nothing rounds. Over HTTP a rate is a decimal string in USD per million tokens, never a JSON number. `RatePerTokenTest`, `CostCalculatorTest` "the spec's worked example is 891 000 000 pico-USD", `PriceRouteTest` "a rate that is not a plain decimal string gives 400 naming it".
4. Rows are append-only and no start lies before now, so the price of a past instant never changes. `PriceAdminServiceTest` "a start one microsecond before now is refused ...", `PriceRouteTest` "any other method gives 405 with Allow".
5. `CostCalculator.cost` does not suspend and does no I/O, so it works where nothing may suspend, such as the end of a stream. Its signature holds this; `CostCalculatorTest` calls it with no coroutine.
6. A failed refresh keeps the last catalog, and an older load never overwrites a newer one. `PriceBookTest`.
7. The first load is tried before the server accepts requests, and its failure does not stop the start. `PriceCatalogRefresherTest` "the catalog is loaded when the server begins taking requests", `PriceNotLoadedRouteTest`.
8. A stored price is answered 201 even if the refresh after it fails, because a retry would add another row. `PriceAdminServiceTest` "a refresh that throws still returns the stored row, or a retry would add another".
9. An adapter fills in `Usage.billing` from what the provider reported, reports an unknown split as `null` and an unreadable tier as `unrecognised`, and changes no reply. `AnthropicUsageReaderTest`, `OpenAiUsageReaderTest`, `AnthropicStreamDecoderTest`, `OpenAiStreamTranslatorTest`.
10. No refused value reaches a body or a log, and the line for an added price holds its ID only. `PriceRouteTest` "no refused value is in the body or the log", "the audit line holds the ID only".

## How it works

- **Money** (`Money.kt`). `RatePerToken` is pico-USD per token, which equals micro-USD per million tokens, so any price with six decimals is exact. `parseOrNull` accepts `0` to `999999.999999`; its pattern bounds the digits before anything is parsed. `Cost` is pico-USD in a `Long`, at most 9.2 million USD.
- **Row** (`ModelPrice.kt`). A `PriceKey` (provider, model, tier), `aboveInputTokens`, `effectiveFrom` and `Rates`. A null rate means unknown, not free.
- **Lookup** (`PriceCatalog.kt:25`). Among the bands whose threshold is 0 or strictly below the call's input, the highest one with a row in effect. In it the latest `effectiveFrom` wins, and equal starts go to the greater ID, which is the later row. Input counts cached and written tokens. The whole call is charged at that row.
- **Calculation** (`CostCalculator.kt:12`). `(input - cached - writes) x input + cached x cache_read + short writes x cache_write + long writes x cache_write_long + output x output`, summed in `BigInteger` and refused past a `Long`. Reasoning tokens are already in the output count. With no split, all writes are charged at `cache_write`, unless `cache_write_long` is set and differs.
- **Request time** is `RequestId.receivedAt` (`RequestId.kt:12`), the millisecond in the UUIDv7. The caller passes it as `at`.
- **Usage detail.** `Usage.billing` (`BillingDetail`): cache writes, their long part, audio tokens and the served tier. Embeddings and estimates have the defaults, so an estimate is priced at `standard`. How each adapter fills it in is in [provider-adapters](provider-adapters.md).
- **Snapshot** (`PriceBook.kt:20`, [pattern](../patterns/catalog-snapshot-for-a-non-suspending-read.md)). The whole table in one immutable `PriceCatalog` behind a `@Volatile` reference. A `Mutex` covers load and publish. A scheduled price starts on time with no refresh, because lookup compares instants.
- **Refresh** (`PriceCatalogRefresher.kt:39`). The first load runs in `afterSingletonsInstantiated`, with 100 ms between attempts, until `startup-timeout`. Then one coroutine on `Dispatchers.Default` reloads every `refresh-interval`. `PriceAdminService.add` also reloads, so a new price holds at once on its own replica. Spring destroys the refresher before the connection pool.
- **Store** (`PostgresPriceStore.kt:19`, [er-prices](../../diagrams/er-prices.md)). Table `model_prices` from `V2__model_prices.sql`. Every operation is one statement: `INSERT ... RETURNING`, a keyset page, a full `SELECT`. IDs and times come from core; instants keep microseconds. It uses the pool of the team store.
- **Deadline** (`StoreGuard.kt:28`), shared with the team store: `Mono.timeout` over acquire and query. Only connection, pool and timeout failures become `PriceStoreUnavailable`; a schema or mapping error stays an exception.
- **Admin API** (`PriceRoutes`, `PriceHandler`, `PriceRequestReader`, `PriceResponseWriter`): `POST` and `GET /admin/v1/prices`, [COST-01](../../specs/COST-01-price-catalog.md) section 4. Auth, `no-store` and paging are those of [auth-and-teams](auth-and-teams.md).
- **`in_effect`** is whether a call now, with the row's key and one token over its threshold, would be charged by this row. It is this replica's view, and `null` until it has loaded a catalog.

## Entering a price

One row per line of a provider's price table. The numbers below are invented, for a mock model.

```bash
curl -sS http://127.0.0.1:8080/admin/v1/prices \
  -H 'Authorization: Bearer <admin key>' -H 'Content-Type: application/json' \
  --data '{
    "provider": "anthropic", "model": "mock-claude", "effective_from": "2027-01-01T00:00:00Z",
    "usd_per_million_tokens": {
      "input": "3", "output": "15", "cache_read": "0.30", "cache_write": "3.75", "cache_write_long": "6"
    }
  }'
```

An argument is visible in the process list, so with a real key put the header in a file and pass `-H @<file>`, as `tools/smoke/prices.sh` does.

- **`model`** is the exact name clients send. A dated name needs its own row.
- **`service_tier`** is the tier the provider reports it served, default `standard`. OpenAI: its `service_tier` as reported (`priority`, `flex`), with `default` as `standard`. Anthropic: the values of `service_tier`, `speed` and `inference_geo` not at their base, joined by `+` in that order, a geography as `geo-<value>` (`priority`, `fast+geo-us`). `unrecognised`, and `default` for `openai`, are refused.
- **`above_input_tokens`** makes a long-context row. Reprice it together with the base row: each band has its own history.
- **`cache_write`** is the provider's default lifetime (Anthropic 5 minutes), `cache_write_long` the longer one (Anthropic 1 hour). Leave out a rate you do not know: a call that needs it is then unpriced, not wrong.
- **`effective_from`** absent or `null` is now. Schedule a change more than `refresh-interval` ahead, and every replica switches at the same instant.
- **To correct a price** add a row with no start. **To withdraw a scheduled one** add a row with the same start and the old rates. Calls already priced keep their price.
- **After a 503** list the prices before a retry: an insert that ran out of time can still have been stored. A repeated row changes no cost.

## Unpriced reasons

Checked in this order; the first that applies is the answer.

| `UnpricedReason` | Meaning | What to do |
|---|---|---|
| `CATALOG_NOT_LOADED` | This replica has loaded no catalog since it started | Look for the refresher's WARN or ERROR; check Postgres |
| `AUDIO_TOKENS` | The provider reported audio tokens | Nothing yet (COST-04) |
| `INCONSISTENT_USAGE` | Cached plus written tokens exceed the input, or long writes exceed writes | A provider or adapter fault |
| `NO_PRICE` | No row in effect for the provider, model, tier and input size | Add a row; check the tier the provider served |
| `NO_RATE` | The row lacks a cache rate the call needs | Add a row with that rate |
| `CACHE_TTL_UNKNOWN` | Cache writes with no lifetime split, and two write rates that differ | On OpenAI, which reports no split, leave `cache_write_long` out |
| `OVERFLOW` | The cost does not fit a `Long` | The counts cannot be real |

## How to extend

- **A new adapter** fills in `Usage.billing` in its usage reader; left at the defaults, its cache writes and tiers are charged as plain standard input. Add its ID to `ProviderNames.ALL`, or its prices are refused, and any other name of its base tier to `BASE_TIER_ALIASES`.
- **A new kind of rate:** a nullable field on `Rates`, a nullable column in a new migration and in the `CHECK`, `PriceRows`, `PriceMembers` with its reader and writer, a count in `BillingDetail`, a `Line` in `CostCalculator`. Start with a failing `CostCalculatorTest` case.
- **A new reason:** a variant of `UnpricedReason`, and a row above.
- **A new consumer** calls `CostCalculator.cost(deployment, usage, requestId.receivedAt)` and handles both results. A sum of costs states how many calls it leaves out, and is computed in Postgres `numeric` (ADR-024).

## Failure behaviour

Pricing fails open on the last snapshot, with no age limit. The admin routes fail closed.

| Condition | Behaviour |
|---|---|
| Postgres down, slow or out of connections | Both routes 503 `price_store_unavailable`, after at most `store-timeout`; pricing goes on, scheduled prices included |
| Postgres down at startup | The start fails at Flyway ([auth-and-teams](auth-and-teams.md)) |
| First load fails after Flyway passed | The start goes on after `startup-timeout`; calls are `CATALOG_NOT_LOADED` until a refresh succeeds |
| A row that cannot be mapped | The refresh fails, the last catalog stays, and the loop goes on |
| A JVM `Error` in the loop | The loop ends until a restart; a price added on this replica still reloads its catalog |
| Client gone after the insert | The row stays; the next refresh picks it up |

**Logs.** The refresher writes one WARN when refreshes start to fail for an outage, one ERROR when they start to fail with an exception, and one INFO on recovery. `StoreGuard` writes `Price store unavailable: cause=... sqlState=...` for each failed operation, so one per interval in an outage. There are no spans or metrics: snapshot age and unpriced calls by reason are OBS-02's.

## Known gaps

- **Per-call fees** such as a web search are not in the provider's `usage`, so such a call would be priced for its tokens only, with no sign of it (COST-04).
- **Audio tokens** have no rate, so the call is unpriced (COST-04).
- **Half an Anthropic cache-write split with no total counts as 0 writes.** With `cache_creation_input_tokens` absent and one of the two `cache_creation` counts absent or unreadable, the other is not used, so the written tokens are missing from the input count and from the cost. `AnthropicUsageReaderTest` "half a split with no total is not taken for the writes" fixes this behaviour.
- **A tier no call reports is accepted.** `geo-global` is an example: `global` is a base value, so the adapter never reports it. So are a misspelt tier and parts in another order. The row shows `in_effect: true` and never charges.
- **Append-only is enforced by code only.** The port has no update or delete and the routes answer 405, but nothing in the database refuses either.
- **Other replicas lag** by up to `refresh-interval` plus one load after an unscheduled change, or longer while they cannot reach Postgres.
- **A price cannot be ended**, only superseded, and calls already priced are never repriced (COST-03).
- **An estimate for a stream refused before its first chunk** has input above 0, and the calculator cannot tell. COST-02 must not price it.
- **OpenAI's billing members are not checked live** (COST-05), nor Anthropic's `inference_geo` on older models (GW-11).
- **The table has no size limit**, and every replica holds all of it. The full load shares the 1 s `store-timeout`: it worked at 50 104 rows and failed at 200 130, where a new price is stored and never comes into use ([smoke](../runs/2026-12-28-smoke-prices.md), COST-06).
- **A start with R2DBC down and Flyway up is slow:** the price load and the team warm-up each retry for 10 s in turn, so the port opened after 24 s instead of 4 s (COST-06).

## Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.prices.store-timeout` | `1s` | One store operation. Positive, at most 10 s |
| `llmgw.prices.refresh-interval` | `30s` | The lag of a new price on other replicas. Positive, at most 5 m |
| `llmgw.prices.startup-timeout` | `10s` | The first load, attempts included. Positive, at most 2 m |

A value out of bounds stops the start and names the property (`StartupFailureTest`).

## Tests

- `gateway-core`: `RatePerTokenTest`, `PriceCatalogTest`, `CostCalculatorTest`, `PriceBookTest`, `PriceAdminServiceTest`, `ServiceTierTest`, `RequestIdTest`, and `InMemoryPriceStoreTest`, which runs `PriceStoreContract` on the fake.
- `gateway-infra`, `integrationTest`: `PostgresPriceStoreIntegrationTest` (the same contract on Postgres), `V2MigrationIntegrationTest`, `PostgresPriceStoreFailureIntegrationTest`.
- `gateway-app`, no Docker: `PriceRouteTest`, `PriceNotLoadedRouteTest`, `PriceCatalogRefresherTest`, `BlockHoundIntegrationTest` "both price routes pass BlockHound ...".
- `gateway-app`, `integrationTest`: `PricesEndToEndTest`, `PriceRefreshAcrossReplicasTest`.
- `InMemoryPriceStoreWiring` puts the fake in every Spring test. `llmgw.test.price-store`, default `memory`, turns it off; `PostgresBackedTest` sets `postgres`.
- Smoke: `tools/smoke/prices.sh`. `PG_FAULT=1` adds the Postgres outage. A restart and two gateways are by hand. `seed-prices.sh` holds the invented prices of the mock models, for other scripts to source.

## Decisions

- [ADR-024](../../DECISIONS.md#adr-024): the money and pricing contract.
- [COST-01 spec](../../specs/COST-01-price-catalog.md), ADR-COST-01-001 to -008: no vendor prices, unpriced with a reason, pico-USD, `Usage.billing`, tier and long context in the row, append-only with a start, the snapshot, request time.

## Gotchas

- `V2MigrationIntegrationTest` "the applied versions are 1 and 2" fails on the next migration: extend its set.
- BlockHound does not watch `Dispatchers.Default`, where the refresher runs, so a blocking call there fails no test ([gotcha](../gotchas/blockhound-does-not-watch-dispatchers-default.md)). `PricesEndToEndTest` loads on `Schedulers.parallel()` for that reason.
- A stored tier outside the `ServiceTier` pattern fails the whole refresh, not one row. Only SQL by hand can store one.
- Price IDs come from `Random.Default`, not the DRBG: they are not secrets.
