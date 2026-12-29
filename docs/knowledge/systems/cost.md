---
id: systems/cost
type: system
title: Cost: an append-only price catalog, a pure calculation that gives an exact cost or the reason there is none, and an append-only usage ledger with one row per billed call
status: active
tags: [cost, prices, money, postgres, admin, usage, ledger, cache-write, service-tier]
related: [patterns/catalog-snapshot-for-a-non-suspending-read, patterns/bounded-queue-then-idempotent-batch, patterns/port-fake-proved-by-a-shared-contract-test, patterns/one-error-funnel, systems/provider-adapters, systems/auth-and-teams, systems/rate-limiting, systems/caching, systems/request-context-and-errors, systems/local-stack, bugs/price-add-gives-500-after-storing-the-row, bugs/price-tier-accepted-that-no-call-or-any-unreadable-call-matches, bugs/team-store-timeout-resumes-on-default-executor, bugs/usage-events-lost-after-close-are-not-all-logged, bugs/stream-usage-event-lost-when-the-span-end-throws, bugs/postgres-deadlock-drops-a-lone-usage-event, gotchas/r2dbc-postgresql-deadlock-is-uncategorized-and-unknown-sqlstates-look-like-an-outage, gotchas/blockhound-does-not-watch-dispatchers-default, gotchas/jackson-big-decimal-float-overflow-raises-bare-number-format-exception]
created: 2026-12-28
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/Billability.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/CallCost.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/CallMeter.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/CostCalculator.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/ModelPrice.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/Money.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceAdminService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceBook.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceCatalog.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/PriceStorePort.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/UsageEvent.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/UsageLedgerPort.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/UsageSink.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ChatCompletionService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/StreamTally.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/embedding/EmbeddingService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/BillingDetail.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ServiceTier.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/request/RequestId.kt
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/openai/OpenAiUsageReader.kt
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/anthropic/AnthropicUsageReader.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/BufferedUsageSink.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LedgerWriter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LossCounter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/SinkCounts.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/UsageSinkStats.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PostgresPriceStore.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PostgresUsageLedger.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PriceRows.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/StoreGuard.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/UsageRows.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V2__model_prices.sql
  - gateway-infra/src/main/resources/db/migration/gateway/V3__usage_ledger.sql
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceHandler.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceRequestReader.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceResponseWriter.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceRoutes.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/chat/GatewayMember.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceCatalogRefresher.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/SnapshotRefresher.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceProperties.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/ProviderNames.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/UsageLedgerConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/UsageLedgerProperties.kt
  - gateway-app/src/main/resources/application.yaml
  - tools/smoke/ledger.sh
  - tools/smoke/prices.sh
  - tools/smoke/seed-prices.sh
---

## Summary

A new deployment has no prices: every call is `NO_PRICE` until an operator enters some, because no vendor price ships in the repository. An operator adds prices under `/admin/v1/prices`, each with the moment it takes effect. `CostCalculator` turns (deployment, usage, request time) into an exact cost, or into the reason there is none, with no I/O. `CallMeter` prices each provider call that was billed or may have been, and sends one event through an in-memory queue to the append-only table `usage_ledger`. The client sees the cost in `x-gateway-cost-usd`, or in `llmgw.cost_usd` beside a stream's `usage`. Built: the catalog and the calculator (COST-01), the ledger (COST-02). Budgets and a query API are COST-03; until then the ledger is read with SQL.

## Contract (never break)

Prices and the calculation:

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

The ledger ([ADR-025](../../DECISIONS.md#adr-025)):

11. One row per provider call that was billed or may have been, and none for a call that was refused or never sent. A new `ProviderFailure` does not compile until `mayHaveBilled` classifies it. `CallMeterTest`, `BillabilityTest`, `UsageLedgerRouteTest`.
12. The key is (`request_id`, `call_index`). A second event with it changes nothing, so a retried append is harmless. `UsageLedgerContract` "a second event with the same ID and other values changes nothing", on the fake and on Postgres.
13. Rows are only added. A row has a cost or a reason, never both and never neither. `V3MigrationIntegrationTest` "a row with both a cost and a reason, or neither, is refused".
14. Unknown usage is null tokens with `usage_unknown`. An estimate is priced only for a call that was answered or a stream that started, and is flagged. `CallMeterTest` "a stream refused before its first chunk has no row, although its estimate has input above 0".
15. The ledger never delays, fails or changes a client's call. `UsageSink.record` does not suspend, block or throw. `UsageSinkBlockHoundTest`, `UsageLedgerRouteTest` "a ledger outage changes no reply, and the rows come once it is over", `UsageLedgerOutageIntegrationTest`.
16. Every loss but a killed process is counted and logged at ERROR. `BufferedUsageSinkTest` "events recorded by many threads while the sink closes are written or logged as lost".
17. The cost a client sees is the one in the row. No cost means unknown, never free: free is `0`. A provider's own `llmgw.cost_usd` or `llmgw.usage_estimated` never passes for the gateway's. `UsageLedgerEndToEndTest`, `ChatRouteTest`, `ChatChunkWriterTest`, `ChatResponseWriterTest`.
18. No prompt, completion or embedding text, key or driver message is in a row or a log line. `UsageLedgerEndToEndTest` "no text of a prompt or a completion is in a row", `BufferedUsageSinkTest` "a refused event is one ERROR with its request ID and the class, never the message".

## How it works: prices

- **Money** (`Money.kt`). `RatePerToken` is pico-USD per token, which equals micro-USD per million tokens, so any price with six decimals is exact. `parseOrNull` accepts `0` to `999999.999999`; its pattern bounds the digits before anything is parsed. `Cost` is pico-USD in a `Long`, at most 9.2 million USD.
- **Row** (`ModelPrice.kt`). A `PriceKey` (provider, model, tier), `aboveInputTokens`, `effectiveFrom` and `Rates`. A null rate means unknown, not free.
- **Lookup** (`PriceCatalog.kt:25`). Among the bands whose threshold is 0 or strictly below the call's input, the highest one with a row in effect. In it the latest `effectiveFrom` wins, and equal starts go to the greater ID, which is the later row. Input counts cached and written tokens. The whole call is charged at that row.
- **Calculation** (`CostCalculator.kt:12`). `(input - cached - writes) x input + cached x cache_read + short writes x cache_write + long writes x cache_write_long + output x output`, summed in `BigInteger` and refused past a `Long`. Reasoning tokens are already in the output count. With no split, all writes are charged at `cache_write`, unless `cache_write_long` is set and differs.
- **Request time** is `RequestId.receivedAt` (`RequestId.kt:12`), the millisecond in the UUIDv7. The caller passes it as `at`.
- **Usage detail.** `Usage.billing` (`BillingDetail`): cache writes, their long part, audio tokens and the served tier. Embeddings and estimates have the defaults, so an estimate is priced at `standard`. How each adapter fills it in is in [provider-adapters](provider-adapters.md).
- **Snapshot** (`PriceBook.kt:20`, [pattern](../patterns/catalog-snapshot-for-a-non-suspending-read.md)). The whole table in one immutable `PriceCatalog` behind a `@Volatile` reference. A `Mutex` covers load and publish. A scheduled price starts on time with no refresh, because lookup compares instants.
- **Refresh** (`PriceCatalogRefresher`, a `SnapshotRefresher`, `SnapshotRefresher.kt:34`, which also keeps the teams' settings fresh). The first load runs in `afterSingletonsInstantiated`, with 100 ms between attempts, until `startup-timeout`. Then one coroutine on `Dispatchers.Default` reloads every `refresh-interval`. `PriceAdminService.add` also reloads, so a new price holds at once on its own replica. Spring destroys the refresher before the connection pool.
- **Store** (`PostgresPriceStore.kt:19`, [er-prices](../../diagrams/er-prices.md)). Table `model_prices` from `V2__model_prices.sql`. Every operation is one statement: `INSERT ... RETURNING`, a keyset page, a full `SELECT`. IDs and times come from core; instants keep microseconds. It uses the pool of the team store.
- **Deadline** (`StoreGuard.kt:25`), shared with the team store and the ledger: `Mono.timeout` over acquire and query. Connection, pool and timeout failures, and a rollback Postgres asks to retry (a deadlock, a serialization failure), become `PriceStoreUnavailable` or `UsageLedgerUnavailable`; a schema or mapping error stays an exception. The driver gives most SQLSTATEs it does not know the type of an outage ([gotcha](../gotchas/r2dbc-postgresql-deadlock-is-uncategorized-and-unknown-sqlstates-look-like-an-outage.md)).
- **Admin API** (`PriceRoutes`, `PriceHandler`, `PriceRequestReader`, `PriceResponseWriter`): `POST` and `GET /admin/v1/prices`, [COST-01](../../specs/COST-01-price-catalog.md) section 4. Auth, `no-store` and paging are those of [auth-and-teams](auth-and-teams.md).
- **`in_effect`** is whether a call now, with the row's key and one token over its threshold, would be charged by this row. It is this replica's view, and `null` until it has loaded a catalog.

## How it works: the ledger

| Ending of the provider call | `outcome` | Tokens | Cost |
|---|---|---|---|
| Answered | `answered` | the provider's, else estimated | priced, or its reason |
| Stream with provider usage, however it ended | by its ending | the provider's | priced, or its reason |
| Stream cut after its first chunk, no provider usage | `failed`, `cancelled`, `crashed` | estimated from the text so far | priced, or its reason |
| Cancelled or crashed with nothing received | `cancelled`, `crashed` | null | `usage_unknown` |
| `UpstreamTimeout` or `UpstreamError` with nothing received | `failed` | null | `usage_unknown` |
| Embeddings reply dropped by a shutdown (`EmbeddingResult.Abandoned`) | `failed` | null | `usage_unknown` |
| Any other `ProviderFailure` with nothing received, `EmbeddingResult.Busy`, refused before the service (401, bad body, budget) | no row | | |
| A hit of the response cache: no provider call | no row | | |

- **Meter** (`CallMeter.kt:17`). `ChatCompletionService` and `EmbeddingService` call it once per provider call, `CallIndex.FIRST` until RTE-02. Its inline `metering` records a cancellation or a bug in a `finally` and catches neither. It runs inside the traced stage, so a span that fails to end cannot record a call twice. A stream is recorded first in the flow's `finally`, before the span's end and `onEnd`. A non-stream call is recorded before its reply is written.
- **Two sinks.** The meter's sink is `UsageSinks`: the ledger first, then `BufferedTokenCharges`, which charges the same tokens to the team's rate limit ([rate-limiting](rate-limiting.md)). A row with `usage_unknown` charges nothing there.
- **Event** (`UsageEvent.kt`). `requested_at` is `RequestId.receivedAt`, the instant that chose the price; `ended_at` is the clock when the call ended. `Usage.extras` is dropped. A model name that is not 1 to 256 visible ASCII characters is stored as `unrecognised`; no price can have such a name.
- **Queue and writer** (`BufferedUsageSink.kt:32`, `LedgerWriter.kt:19`, [pattern](../patterns/bounded-queue-then-idempotent-batch.md)). `record` is a `trySend` to a bounded `Channel`. One coroutine on `Dispatchers.Default` takes what is queued, at most 500 events, and appends it, so a lone event is written at once and batches form only while an append is in flight. It uses one connection of the shared pool of 10 at a time.
- **Append** (`PostgresUsageLedger.kt:15`, `UsageRows.kt`, [er-usage-ledger](../../diagrams/er-usage-ledger.md)). `INSERT ... SELECT FROM unnest(...) ON CONFLICT DO NOTHING`: one array per column and one SQL text for every batch size, all rows or none. Enum values are written out in `UsageRows`, so renaming a constant changes no stored data.
- **Retry.** An outage keeps the batch and tries again after 100 ms, doubling to 5 s, for as long as it lasts. An exception means a refused row or a bug: the batch goes in one event at a time, and an event that fails alone is dropped as `refused`.
- **Stop.** The web server stops first. `close()` then lets the writer finish the queue for at most `shutdown-timeout`. Spring closes the sink before the ledger and the pool, because it is built from them (`UsageLedgerShutdownTest`).
- **What a client sees.** `x-gateway-cost-usd` on a 200 chat or embeddings reply. A hit of the response cache has `0`, though its body repeats the first call's `usage`; what it saved is not recorded ([caching](caching.md)). On a stream, `llmgw.cost_usd` on the chunk that carries `usage`, only with `include_usage`. The value is a decimal string in USD, exact, at most 12 decimals. `withGatewayMember` builds the one `llmgw` object: the provider's members without the gateway's two names, then the gateway's.

## Reading the ledger

`cost` is pico-USD: divide by `1e12`. A Postgres `sum` of `bigint` is `numeric`, so it cannot overflow. State the rows with no cost beside every sum.

```bash
docker compose -f deploy/compose.yaml exec -T postgres psql -U llmgw -d llmgw -c "<query>"
```

One request, by the `x-request-id` of its reply:

```sql
SELECT call_index, operation, outcome, model, input_tokens, output_tokens, usage_estimated,
       cost / 1e12 AS usd, unpriced_reason
FROM usage_ledger
WHERE request_id = '<x-request-id>'
ORDER BY call_index;
```

A team's day in UTC, by model. A period is a range of `request_id`, the only index; `requested_at` is not indexed. The first 48 bits of a UUIDv7 are the millisecond.

```sql
WITH day AS (
    SELECT (lpad(to_hex((extract(epoch FROM at) * 1000)::bigint), 12, '0') || repeat('0', 20))::uuid AS start,
           (lpad(to_hex((extract(epoch FROM at + interval '1 day') * 1000)::bigint), 12, '0') || repeat('0', 20))::uuid AS stop
    FROM (VALUES (timestamptz '2026-12-28 00:00Z')) AS v (at)
)
SELECT model, count(*) AS calls, sum(cost) / 1e12 AS usd, count(*) FILTER (WHERE cost IS NULL) AS without_cost
FROM usage_ledger, day
WHERE request_id >= day.start AND request_id < day.stop AND team_id = '<team id>'
GROUP BY model
ORDER BY usd DESC NULLS LAST;
```

The share of rows with no cost, by reason:

```sql
SELECT coalesce(unpriced_reason, 'priced') AS result, count(*) AS calls,
       round(100.0 * count(*) / sum(count(*)) OVER (), 2) AS percent
FROM usage_ledger
GROUP BY unpriced_reason
ORDER BY calls DESC;
```

`price_id` names the `model_prices` row that gave the cost, so a cost can be recomputed.

## What can be lost

An event is lost only in these cases. Each line `Usage events lost: reason={} lost={} sinceStart={}` is an ERROR, at most one a minute per reason; from `close()` on there is no limit, so the `lost=` values add up to the count.

| Reason | When | Trace of it |
|---|---|---|
| `buffer_full` | The queue is full: Postgres has been away for longer than the queue can hold. The new event is dropped | counted, ERROR |
| `refused` | Postgres refuses the row, or the SQL is wrong | counted, ERROR, and one ERROR with the request ID, class and SQLSTATE |
| `shutdown` | Still unwritten after `shutdown-timeout`, or when an `Error` ended the writer | counted, ERROR |
| `closed` | The call ended after `close()`, or after an `Error` ended the writer | counted, ERROR |
| Process killed or out of memory | What is queued and in flight: about one append with Postgres healthy, the whole queue in an outage | **none** |

A lost event is not in any table, so compare the ledger with the provider's invoice. A ledger below the invoice is also expected from `usage_unknown` rows and estimates.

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
| `USAGE_UNKNOWN` | Nobody reported what the call used. Only `CallMeter` gives it, never the calculator | Count it beside a sum: the provider may have billed the call |

The ledger stores them in lower case (`no_price`).

## How to extend

- **A new adapter** fills in `Usage.billing` in its usage reader; left at the defaults, its cache writes and tiers are charged as plain standard input. Add its ID to `ProviderNames.ALL`, or its prices are refused, and any other name of its base tier to `BASE_TIER_ALIASES`.
- **A new kind of rate:** a nullable field on `Rates`, a nullable column in a new migration and in the `CHECK`, `PriceRows`, `PriceMembers` with its reader and writer, a count in `BillingDetail`, a `Line` in `CostCalculator`. Start with a failing `CostCalculatorTest` case.
- **A new reason:** a variant of `UnpricedReason`, its text in `UsageRows`, and a row above.
- **Another provider call in a request** (a retry, a repair, an embedding for a lookup) takes the next `CallIndex` and goes through `CallMeter`. Two calls with one index lose the second, which shows as `duplicates`.
- **A new consumer of prices** calls `CostCalculator.cost(deployment, usage, requestId.receivedAt)` and handles both results. A sum of costs states how many calls it leaves out, and is computed in Postgres `numeric` (ADR-024).

## Failure behaviour

Pricing fails open on the last snapshot, with no age limit. The admin routes fail closed. The ledger fails open: the call is already paid for, so its bookkeeping refuses nothing.

| Condition | Behaviour |
|---|---|
| Postgres down, slow or out of connections | Both routes 503 `price_store_unavailable`, after at most `store-timeout`; pricing goes on, scheduled prices included. Usage events wait in memory and are written once it is back |
| A full Postgres outage longer than `llmgw.auth.cache.ttl` | Auth answers 503 to every new call ([auth-and-teams](auth-and-teams.md)), so no new events come: the queue has to hold about 30 s of calls |
| An append that timed out after it committed | Retried; the key makes it count once, as a `duplicate` |
| A deadlock on an append | Retried ([bug](../bugs/postgres-deadlock-drops-a-lone-usage-event.md)) |
| Catalog not loaded | The row has its tokens and `catalog_not_loaded`; the reply has no cost |
| Postgres down at startup | The start fails at Flyway ([auth-and-teams](auth-and-teams.md)) |
| First load fails after Flyway passed | The start goes on after `startup-timeout`; calls are `CATALOG_NOT_LOADED` until a refresh succeeds |
| A row that cannot be mapped | The refresh fails, the last catalog stays, and the loop goes on |
| A JVM `Error` in the loop | The loop ends until a restart; a price added on this replica still reloads its catalog |
| Client gone after the insert | The row stays; the next refresh picks it up |

**Logs.** The refresher writes one WARN when refreshes start to fail for an outage, one ERROR when they start to fail with an exception, and one INFO on recovery. `StoreGuard` writes `Price store unavailable: cause=... sqlState=...` for each failed operation, so one per interval in an outage. The ledger writer gives one WARN `Usage ledger appends fail, so events wait in memory` and one INFO `Usage ledger appends work again` per outage, beside `StoreGuard`'s `Usage ledger store unavailable` WARN per failed append.

**Counters.** `BufferedUsageSink.stats()` gives `recorded`, `written`, `duplicates`, `waiting` and `lost` by reason; at rest `recorded` is the sum of the others. `duplicates` above 0 with no append timeout means two calls shared an index, a bug. Nothing exports them, the snapshot age or unpriced calls by reason until OBS-02. An append has no span, because it serves many requests and runs after them; the request ID joins a row to its trace.

## Known gaps

- **A provider's `llmgw` that is not an object** passes through on chat replies and chunks. It has no `cost_usd` member to be read as ours.
- **Per-call fees** such as a web search are not in the provider's `usage`, so such a call would be priced for its tokens only, with no sign of it (COST-04).
- **Audio tokens** have no rate, so the call is unpriced (COST-04).
- **Half an Anthropic cache-write split with no total counts as 0 writes.** With `cache_creation_input_tokens` absent and one of the two `cache_creation` counts absent or unreadable, the other is not used, so the written tokens are missing from the input count and from the cost. `AnthropicUsageReaderTest` "half a split with no total is not taken for the writes" fixes this behaviour.
- **A tier no call reports is accepted.** `geo-global` is an example: `global` is a base value, so the adapter never reports it. So are a misspelt tier and parts in another order. The row shows `in_effect: true` and never charges.
- **Append-only is enforced by code only.** Neither port has an update or a delete and the price routes answer 405, but nothing in the database refuses either.
- **Other replicas lag** by up to `refresh-interval` plus one load after an unscheduled change, or longer while they cannot reach Postgres.
- **A price cannot be ended**, only superseded, and calls already priced are never repriced (COST-03).
- **Some `usage_unknown` rows were never billed or never sent**, such as a call cancelled while it waited for a connection. That a refusal such as a 429 is not billed is this project's reading, not a vendor's statement.
- **An Anthropic stream cut before its usage** is priced on the estimate, although `message_start` held the real input count.
- **An SQLSTATE the driver does not know is retried without end.** Should one row always raise one, the queue behind it fills and `buffer_full` shows it.
- **An `Error` in the writer ends it until a restart.** Later events are lost as `closed`, with the ERROR lines.
- **The ledger does not say** which API key made the call or which agent run it belongs to (AGT-08).
- **No retention or partitioning.** The table grows by one row per call. The primary key is in time order, so it can be partitioned by range of `request_id`.
- **The memory of a full queue is an estimate:** 0.6 KB an event, about 6 MB at the default. Not measured.
- **OpenAI's billing members are not checked live** (COST-05), nor Anthropic's `inference_geo` on older models (GW-11).
- **The table has no size limit**, and every replica holds all of it. The full load shares the 1 s `store-timeout`: it worked at 50 104 rows and failed at 200 130, where a new price is stored and never comes into use ([smoke](../runs/2026-12-28-smoke-prices.md), COST-06).
- **A start with R2DBC down and Flyway up is slow:** the price load and the team warm-up each retry for 10 s in turn, so the port opened after 24 s instead of 4 s. RL-01 added a third such load, the team settings; not measured since (COST-06).

## Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.prices.store-timeout` | `1s` | One store operation. Positive, at most 10 s |
| `llmgw.prices.refresh-interval` | `30s` | The lag of a new price on other replicas. Positive, at most 5 m |
| `llmgw.prices.startup-timeout` | `10s` | The first load, attempts included. Positive, at most 2 m |
| `llmgw.usage-ledger.store-timeout` | `2s` | One append of up to 500 rows, acquire and query. Positive, at most 10 s |
| `llmgw.usage-ledger.buffer-size` | `10000` | Events held in memory besides the batch being written: 30 s at about 330 calls/s. 1000 to 1000000 |
| `llmgw.usage-ledger.shutdown-timeout` | `5s` | What the last writes may add to a shutdown. Positive, at most 30 s |

A value out of bounds stops the start and names the property (`StartupFailureTest`). The batch size, the pauses and the one line a minute are constants in `LedgerWriter` and `LossCounter`.

## Tests

- `gateway-core`: `RatePerTokenTest`, `PriceCatalogTest`, `CostCalculatorTest`, `PriceBookTest`, `PriceAdminServiceTest`, `ServiceTierTest`, `RequestIdTest`, `CostTest`, `BillabilityTest`, `CallMeterTest`, the event cases of `ChatCompletionServiceTest`, `ChatCompletionServiceStreamTest` and `EmbeddingServiceTest`, and `InMemoryPriceStoreTest` and `InMemoryUsageLedgerTest`, which run `PriceStoreContract` and `UsageLedgerContract` on the fakes.
- `gateway-infra`, no Docker: `BufferedUsageSinkTest` on virtual time, `UsageSinkBlockHoundTest` with 32 recording threads.
- `gateway-infra`, `integrationTest`: `PostgresPriceStoreIntegrationTest` and `PostgresUsageLedgerIntegrationTest` (the same contracts on Postgres), `V2MigrationIntegrationTest`, `V3MigrationIntegrationTest`, `PostgresPriceStoreFailureIntegrationTest`, `PostgresUsageLedgerFailureIntegrationTest`.
- `gateway-app`, no Docker: `PriceRouteTest`, `PriceNotLoadedRouteTest`, `PriceCatalogRefresherTest`, `UsageLedgerRouteTest`, the cost cases of `ChatRouteTest`, `ChatStreamRouteTest`, `EmbeddingRouteTest`, `ChatChunkWriterTest` and `ChatResponseWriterTest`, `BlockHoundIntegrationTest` "both price routes pass BlockHound ...".
- `gateway-app`, `integrationTest`: `PricesEndToEndTest`, `PriceRefreshAcrossReplicasTest`, `UsageLedgerEndToEndTest`, `UsageLedgerOutageIntegrationTest`, `UsageLedgerShutdownTest`, `UsageLedgerBlockHoundIntegrationTest`.
- `InMemoryPriceStoreWiring` and `InMemoryUsageLedgerWiring` put the fakes in every Spring test. `llmgw.test.price-store` and `llmgw.test.usage-ledger`, default `memory`, turn them off; `PostgresBackedTest` sets both to `postgres`. `BufferedUsageSink` is the real one in every context, so a test polls for its rows.
- Smoke: `tools/smoke/prices.sh`. `PG_FAULT=1` adds the Postgres outage. A restart and two gateways are by hand. `seed-prices.sh` holds the invented prices of the mock models, for other scripts to source. `tools/smoke/ledger.sh` checks rows, header and chunk member against costs computed in the shell; `PG_FAULT=1` adds the outage. SIGTERM and SIGKILL are by hand.

## Decisions

- [ADR-024](../../DECISIONS.md#adr-024): the money and pricing contract. [ADR-025](../../DECISIONS.md#adr-025): the ledger contract. [ADR-010](../../DECISIONS.md#adr-010): a bounded queue and batched inserts, no broker.
- [COST-01 spec](../../specs/COST-01-price-catalog.md), ADR-COST-01-001 to -008: no vendor prices, unpriced with a reason, pico-USD, `Usage.billing`, tier and long context in the row, append-only with a start, the snapshot, request time.
- [COST-02 spec](../../specs/COST-02-usage-ledger.md), ADR-COST-02-001 to -006: the transport, the key, unknown usage, metering in core, the cost in a header and beside a stream's usage, retry forever and drop the newest.

## Gotchas

- `V5MigrationIntegrationTest` "the applied versions are 1 to 5" fails on the next migration: move the test there and extend its set.
- A block passed to `CallMeter.metering` reports its own ending as its last act. An exception after that records the call twice under one key, and the second event is dropped as a duplicate.
- A success must not reset the limit on loss lines ([bug](../bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md)).
- BlockHound does not watch `Dispatchers.Default`, where the refresher and the ledger writer run, so a blocking call there fails no test ([gotcha](../gotchas/blockhound-does-not-watch-dispatchers-default.md)). `PricesEndToEndTest` and `UsageLedgerBlockHoundIntegrationTest` use `Schedulers.parallel()` for that reason.
- A stored tier outside the `ServiceTier` pattern fails the whole refresh, not one row. Only SQL by hand can store one.
- Price IDs come from `Random.Default`, not the DRBG: they are not secrets.
