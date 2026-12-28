---
id: COST-01
title: Price catalog: input, output and cached-input prices per model, with effective dates
status: done   # not-started | in-progress | done | blocked | skipped
needs: [GW-04]
owner: —
updated: 2026-12-28
references:
  - https://platform.claude.com/docs/en/about-claude/pricing
  - https://platform.claude.com/docs/en/build-with-claude/prompt-caching
  - https://platform.claude.com/docs/en/manage-claude/data-residency
  - https://github.com/anthropics/anthropic-sdk-python/blob/main/src/anthropic/types/usage.py
  - https://github.com/openai/openai-python/blob/main/src/openai/types/completion_usage.py
  - https://github.com/openai/openai-python/blob/main/src/openai/types/chat/completion_create_params.py
  - https://github.com/openai/openai-python/blob/main/src/openai/types/chat/chat_completion.py
  - https://github.com/BerriAI/litellm/blob/main/model_prices_and_context_window.json
  - https://github.com/BerriAI/litellm/blob/main/litellm/cost/README.md
  - https://github.com/langfuse/langfuse-docs/blob/main/content/docs/observability/features/token-and-cost-tracking.mdx
  - https://github.com/OpenRouterTeam/docs/blob/main/guides/overview/models.mdx
  - https://github.com/postgres/postgres/blob/REL_18_STABLE/doc/src/sgml/btree-gist.sgml
  - https://github.com/postgres/postgres/blob/REL_18_STABLE/doc/src/sgml/rangetypes.sgml
---

# COST-01: Price catalog: input, output and cached-input prices per model, with effective dates

## 1. Context and goal

The gateway knows how many tokens a call used, and nothing of what they cost. VISION's pillar 4 wants a cost for every call in an append-only ledger, and its platform team manages prices through the admin API.

After this item an operator enters prices under `/admin/v1/prices`, each with the moment it takes effect, and core has a pure function from (deployment, usage, request time) to an exact cost or an explicit "unpriced" with its reason. COST-02 calls that function and records the result. RTE-03 reads the same catalog.

The rule behind most decisions here: **a wrong cost is worse than no cost.** A call the catalog cannot price correctly is unpriced and says why. It is never 0 and never priced at a rate that is known not to apply.

## 2. Scope

### In
- **Core:** money types, `ModelPrice`, `PriceCatalog` (lookup), `CostCalculator`, `PriceBook` (the current snapshot), `PriceAdminService`, `PriceStorePort`.
- **Usage:** `Usage.billing` carries what a price depends on beyond the three counts: cache writes and their TTL split, audio tokens, service tier. Both adapters fill it in.
- **Infra:** migration `V2`, `PostgresPriceStore`.
- **App:** `POST` and `GET /admin/v1/prices`, the snapshot refresher, wiring, configuration.
- **Tests:** an in-memory price store wired like `InMemoryTeamStore`, a store contract, `tools/smoke/prices.sh`.

### Out
- Pricing an actual call: events, ledger, headers, `llmgw` on the usage chunk (COST-02). In this item no request path calls `CostCalculator`.
- Vendor prices in the repository (ADR-COST-01-001).
- Update, delete and back-dating (ADR-COST-01-006). Aliases and date stripping (ADR-COST-01-005). Per-team prices, markup, currencies other than USD: nothing asks for them.
- Audio rates and per-call fees such as web search: proposed row COST-04. A call that reports audio tokens is unpriced. **Known gap:** a per-search fee does not appear in OpenAI's `usage`, so such a call would be priced for its tokens only.
- CLI commands (CLI-03). Metrics (OBS-02).

### What COST-02 gets

| Need | Provided |
|---|---|
| A price inside `onEnd`, which must not suspend | `CostCalculator.cost` is not `suspend` and does no I/O |
| Never fail a paid answer | It returns a value for every `Usage`; overflow is a reason, not an exception |
| Request time | `RequestId.receivedAt` |
| An explainable ledger row | `Priced` holds the whole `ModelPrice`, ID and rates |
| The tier and cache split on streams | They are in `Usage`, so `StreamSummary` already carries them |

COST-02 must still not price the estimated usage of a stream refused before its first chunk (`started` false and `estimated` true), whose input is above 0. The calculator cannot see that.

## 3. Acceptance criteria

- [x] `POST /admin/v1/prices` stores a price and answers 201; `GET` lists every row ever added, in creation order. The fields behave as in section 4.
- [x] A rate is accepted only as a decimal string that fits pico-USD per token exactly; a JSON number, an exponent, a sign or a seventh decimal is a 400 naming the member.
- [x] At any instant the row in effect is the one with the latest `effective_from` not after it, ties going to the later row. A scheduled price takes effect with no write and no refresh.
- [x] `effective_from` before now is a 400. No route changes or removes a row.
- [x] `CostCalculator` gives the exact cost of section 5's worked example, and each `UnpricedReason` has a test that produces it.
- [x] No price in effect, a catalog not loaded, a missing rate and an overflow are `Unpriced`, never 0 and never an exception.
- [x] The Anthropic 5-minute and 1-hour write counts, and the served tier of both providers, reach `Usage.billing` on streams and non-streams. The bodies clients receive do not change, except when Anthropic sends a cache-write split with no total (Log, Review findings).
- [x] With Postgres down after startup the last snapshot keeps serving, `/v1` is unaffected, and both price routes give 503 `price_store_unavailable`.
- [x] A price added on one replica is used there at once and by any other within `llmgw.prices.refresh-interval`.
- [x] `./gradlew test` passes with no Docker daemon.
- [x] No price of a real vendor model is in the repository outside ADR and research prose.
- [x] `verify-gates` green (coverage: core ≥ 80%, overall ≥ 70%)
- [x] Smoke scenarios in section 8 pass (`gateway-smoke`), report in `docs/knowledge/runs/`
- [x] Eval: n/a, no threshold or classifier
- [x] Living docs updated (`docs-update`), including `systems/cost`

## 4. Contract

Nothing under `/v1` changes. Both routes need the admin key and inherit GW-04's rules: 401s, `Cache-Control: no-store`, no failure quotes a value, unknown members refused.

| Route | Success | Errors |
|---|---|---|
| `POST /admin/v1/prices` | 201 price | 400, 503 `price_store_unavailable` |
| `GET /admin/v1/prices?limit&after` | 200 list of prices, ascending by `id` | 400, 503 `price_store_unavailable` |

Any other method is 405 with `Allow: GET, POST`.

```json
{
  "provider": "anthropic",
  "model": "mock-claude",
  "service_tier": "standard",
  "above_input_tokens": 0,
  "effective_from": "2027-01-01T00:00:00Z",
  "usd_per_million_tokens": {
    "input": "3",
    "output": "15",
    "cache_read": "0.30",
    "cache_write": "3.75",
    "cache_write_long": "6"
  }
}
```

The numbers are invented, for a mock model. The reply is the same object with `id`, `created_at` and `in_effect` added, defaults filled in, absent rates as `null`, and rates in shortest form (`"0.3"`).

| Member | Rule | `param` on failure |
|---|---|---|
| `provider` | `openai` or `anthropic`: a provider the gateway has an adapter for, enabled or not | `provider` |
| `model` | 1 to 256 visible ASCII characters, no spaces: the exact name clients send | `model` |
| `service_tier` | optional, default `standard`; `^[a-z0-9][a-z0-9_.+-]{0,63}$`. Refused: `unrecognised`, which would price every unreadable tier, and `default` for `openai`, which is reported as `standard` | `service_tier` |
| `above_input_tokens` | optional, default 0; an integer from 0 to 1 000 000 000. The row applies when the call's input tokens are **strictly over** it | `above_input_tokens` |
| `effective_from` | absent or `null` means now; otherwise RFC 3339, not before now | `effective_from` |
| `usd_per_million_tokens` | an object | `usd_per_million_tokens` |
| `.input`, `.output` | required; `"0"` is allowed and means free (an embedding model's output) | `usd_per_million_tokens.<name>` |
| `.cache_read`, `.cache_write`, `.cache_write_long` | optional; absent or `null` means no known rate, so a call that needs it is unpriced | `usd_per_million_tokens.<name>` |

A rate matches `^(0|[1-9][0-9]{0,5})(\.[0-9]{1,6})?$`: at most 999999.999999 USD per million tokens. The six decimals are exact in pico-USD, and the pattern bounds the parse, so no `BigDecimal` meets client text ([gotcha](../knowledge/gotchas/jackson-big-decimal-float-overflow-raises-bare-number-format-exception.md)).

**Cache write columns.** `cache_write` is the provider's default lifetime (Anthropic 5 minutes, OpenAI 30 minutes); `cache_write_long` is the longer one (Anthropic 1 hour).

**`service_tier`** is what the provider reports it served, not what the client asked for:

| Reported | Tier |
|---|---|
| OpenAI `service_tier` absent, `null` or `default` | `standard` |
| any other OpenAI `service_tier` | as reported: `priority`, `flex`, ... |
| Anthropic `service_tier`, `speed`, `inference_geo` all at their base value or absent | `standard` |
| any that is not at its base value | those values joined by `+` in that order, a geography as `geo-<value>`: `priority`, `fast`, `fast+geo-us` |
| not a string, or outside the pattern | `unrecognised` |

Base values are `standard`, `standard`, and `global` or `not_available`. An Anthropic workspace can default to `us`, which costs 1.1 times as much and which the client never sees, so the geography has to count.

**`in_effect`** is `true` when a call now, with this row's provider, model and tier and one token over its threshold, would be charged by this row. It is `null` until this replica has loaded a catalog. It is computed from the replica's snapshot, so on another replica it can lag by the refresh interval.

**Retries.** A repeated `POST` adds an equal row that supersedes the first with the same rates. No cost changes, so there is no idempotency key.

**Error row** (new, frozen by ADR-015 once shipped):

| Condition | Variant | Status | `type` | `code` | `message` |
|---|---|---|---|---|---|
| Store down, slow or pool exhausted | `PriceStoreUnavailable` | 503 | `server_error` | `price_store_unavailable` | `The gateway cannot reach its price store. Include the request ID <id> if you report it.` |

Validation failures use `InvalidRequest` with `code: invalid_request`.

## 5. Design

### Modules and ports

| Module | Package | Holds |
|---|---|---|
| `gateway-core` | `.gateway.core.cost` | `RatePerToken`, `Cost`, `Rates`, `PriceId`, `PriceKey`, `ModelPrice`, `PriceCatalog`, `CostCalculator`, `CallCost`, `UnpricedReason`, `PriceStorePort`, `PriceBook`, `PriceAdminService` |
| `gateway-core` | `.gateway.core.chat` | `BillingDetail`, `ServiceTier`, `Usage.billing` |
| `gateway-core` | `.gateway.core.request` | `RequestId.receivedAt` |
| `gateway-core` | `.gateway.core.error` | `PriceStoreUnavailable` and its row |
| `gateway-core` `testFixtures` | `.gateway.core.cost` | `InMemoryPriceStore`, `PriceStoreContract` |
| `gateway-providers` | `.openai`, `.anthropic` | the two usage readers fill in `billing` |
| `gateway-infra` | `.gateway.infra.postgres` | `PostgresPriceStore`, `PriceRows`; `StoreGuard`, extracted from `PostgresTeamStore.guarded` |
| `gateway-app` | `.gateway.app.admin` | `PriceRoutes`, `PriceHandler`, `PriceRequestReader`, `PriceResponseWriter` |
| `gateway-app` | `.gateway.app.config` | `PriceProperties`, `PriceConfiguration`, `PriceCatalogRefresher` |

No new module or library.

```kotlin
// gateway-core, .gateway.core.cost
/** pico-USD per token, which equals micro-USD per million tokens. */
@JvmInline value class RatePerToken(val picoUsd: Long) {
    /** Shortest decimal, USD per million tokens. */
    fun toUsdPerMillion(): String
    companion object { fun parseOrNull(usdPerMillion: String): RatePerToken? }
}

/** pico-USD, exact. */
@JvmInline value class Cost(val picoUsd: Long)

data class Rates(
    val input: RatePerToken,
    val output: RatePerToken,
    val cacheRead: RatePerToken?,
    val cacheWrite: RatePerToken?,
    val cacheWriteLong: RatePerToken?,
)

data class PriceKey(val provider: ProviderId, val model: ModelName, val tier: ServiceTier)

data class ModelPrice(
    val id: PriceId,
    val key: PriceKey,
    val aboveInputTokens: TokenCount,
    val effectiveFrom: Instant,
    val rates: Rates,
    val createdAt: Instant,
)

/** Immutable. Built once per snapshot. */
class PriceCatalog(prices: List<ModelPrice>) {
    fun inEffect(key: PriceKey, inputTokens: TokenCount, at: Instant): ModelPrice?
}

sealed interface CallCost {
    data class Priced(val cost: Cost, val price: ModelPrice) : CallCost
    data class Unpriced(val reason: UnpricedReason) : CallCost
}

enum class UnpricedReason {
    CATALOG_NOT_LOADED, NO_PRICE, NO_RATE, CACHE_TTL_UNKNOWN, AUDIO_TOKENS, INCONSISTENT_USAGE, OVERFLOW,
}

class CostCalculator(private val catalog: () -> PriceCatalog?) {
    /** Total: every [usage] gives a value, never an exception. */
    fun cost(deployment: Deployment, usage: Usage, at: Instant): CallCost
}

/** Never throws for an expected failure. */
interface PriceStorePort {
    suspend fun add(price: ModelPrice): StoreResult<ModelPrice>
    suspend fun list(page: PageRequest): StoreResult<Page<ModelPrice>>
    /** Every row: the catalog holds them all in memory. */
    suspend fun loadAll(): StoreResult<List<ModelPrice>>
}

/** The snapshot in use. A failed refresh keeps the last one. */
class PriceBook(private val store: PriceStorePort) {
    val catalog: PriceCatalog?          // @Volatile, null until the first load
    suspend fun refresh(): Boolean      // serialised by a Mutex
}
```

```kotlin
// gateway-core, .gateway.core.chat
/** What a price depends on beyond [Usage]'s three counts, as the provider reported it. */
data class BillingDetail(
    /** A subset of `inputTokens`, disjoint from `cachedInputTokens`. */
    val cacheWriteTokens: TokenCount = TokenCount(0),
    /** The part of [cacheWriteTokens] with the longer lifetime; null when the provider gave no split. */
    val longCacheWriteTokens: TokenCount? = null,
    /** Input and output together. */
    val audioTokens: TokenCount = TokenCount(0),
    val tier: ServiceTier = ServiceTier.STANDARD,
)
data class Usage(/* as today */, val billing: BillingDetail = BillingDetail())
```

The `Mutex` matters for one race: a periodic load that began before an insert must not publish after the load that followed it.

### Lookup and calculation

`inEffect`: among rows of the exact key whose `aboveInputTokens` is 0 or below the call's input, take the highest threshold that has a row in effect at `at`; in that threshold, the row with the greatest (`effectiveFrom`, `id`). `inputTokens` counts cached and written tokens, as both vendors' thresholds do.

`cost`, in this order:

| Step | Unpriced when |
|---|---|
| Catalog | none loaded: `CATALOG_NOT_LOADED` |
| Audio | `audioTokens` above 0: `AUDIO_TOKENS` |
| Consistency | `cached + writes > input`, or long writes over writes: `INCONSISTENT_USAGE` |
| Row | none in effect: `NO_PRICE` |
| Cache read | tokens above 0 and no rate: `NO_RATE` |
| Cache write, split known | short or long tokens above 0 and no rate for them: `NO_RATE` |
| Cache write, split unknown | no `cache_write` rate: `NO_RATE`; a `cache_write_long` rate that differs from it: `CACHE_TTL_UNKNOWN`; otherwise all at `cache_write` |
| Sum | does not fit a `Long`: `OVERFLOW` |

`cost = (input - cached - writes) x input + cached x cacheRead + short x cacheWrite + long x cacheWriteLong + output x output`

Reasoning tokens are already in the output count and are not added. The sum runs in `BigInteger` and is checked with `bitLength() <= 63`, so there is no rounding and no exception. A `Long` of pico-USD holds 9.2 million USD, or 9.2 million tokens at the highest rate the API accepts.

**Worked example** (the JSON of section 4): input 100, of which 20 read and 30 written, 10 of those long; output 40.
50 x 3 000 000 + 20 x 300 000 + 20 x 3 750 000 + 10 x 6 000 000 + 40 x 15 000 000 = **891 000 000 pico-USD** (0.000891 USD).

### Usage readers

- **Anthropic:** `UsageCounts` keeps `cache_creation.ephemeral_5m_input_tokens` and `ephemeral_1h_input_tokens`, `service_tier`, `speed` and `inference_geo`. `message_delta` has none of them, so `updatedBy` keeps the values of `message_start`, as it does for counts. A split that is absent, unreadable or does not add up to `cache_creation_input_tokens` is unknown (`null`); usage itself stays valid.
- **OpenAI chat:** `cacheWriteTokens` from `prompt_tokens_details.cache_write_tokens`, with the split always unknown, because this API reports only the total. Audio from both detail objects. The tier comes from the completion, or from the chunk that carries `usage`, so the reader takes the parent node. An unreadable `cache_write_tokens` or `audio_tokens` counts as 0, as an unreadable `cached_tokens` counts as absent today.
- **Embeddings and estimates:** the defaults. An estimate is priced at `standard`; `estimated` already marks it.
- `extras` and `service_tier` in the reply stay as they are, so no client sees a difference.

### Data

Postgres is the source of truth. Each replica holds one in-memory snapshot of the whole table. No Redis, no broker.

`V2__model_prices.sql`:

```sql
-- Append-only: a correction or a new price is a new row. Rates are pico-USD per token (= micro-USD per million tokens).
CREATE TABLE model_prices (
    id                    uuid        PRIMARY KEY,
    provider              text        NOT NULL,
    model                 text        NOT NULL,
    service_tier          text        NOT NULL,
    above_input_tokens    bigint      NOT NULL,
    effective_from        timestamptz NOT NULL,
    input_rate            bigint      NOT NULL,
    output_rate           bigint      NOT NULL,
    cache_read_rate       bigint,
    cache_write_rate      bigint,
    cache_write_long_rate bigint,
    created_at            timestamptz NOT NULL,
    CONSTRAINT model_prices_not_negative CHECK (
        above_input_tokens >= 0 AND input_rate >= 0 AND output_rate >= 0
        AND cache_read_rate >= 0 AND cache_write_rate >= 0 AND cache_write_long_rate >= 0
    )
);
```

A `CHECK` whose value is null passes, so the optional rates need no `IS NULL` branch. The primary key serves both queries: the keyset list and the full load. No other index, because lookups happen in memory. `id`, `created_at` and the default `effective_from` come from core.

| Operation | Statement |
|---|---|
| `add` | `INSERT ... RETURNING ...`, one statement |
| `list` | `WHERE id > :after ORDER BY id LIMIT :limit`, with one extra row for `has_more` |
| `loadAll` | `SELECT ... FROM model_prices` |

### Flow

```mermaid
sequenceDiagram
    participant O as Operator
    participant A as gateway-app (admin)
    participant B as PriceBook
    participant P as Postgres
    participant R as PriceCatalogRefresher
    R->>B: refresh() before the server binds, then every 30 s
    B->>P: SELECT all rows
    B->>B: publish an immutable PriceCatalog
    O->>A: POST /admin/v1/prices
    A->>P: INSERT ... RETURNING
    A->>B: refresh()
    A-->>O: 201, in_effect
    Note over B: COST-02: CostCalculator.cost(...) reads the snapshot, no I/O
```

### Failure model

**Timeouts.** `llmgw.prices.store-timeout` (1 s) per operation, through the same `Mono.timeout` guard as the team store. No retry inside an operation; the refresher tries again at its next tick.

**Cancellation.** A client that disconnects after the insert leaves the row stored; the periodic refresh picks it up.

| Dependency | State | Behaviour | Why |
|---|---|---|---|
| Postgres | down or hung at runtime | **Fail open** for pricing: the last snapshot serves with no age limit, and scheduled prices in it still start on time. Admin routes fail closed with 503 | A write needs the same database, so during a full outage the snapshot cannot be behind. Refusing a paid answer over its price helps nobody |
| Postgres | reachable from other replicas only | This replica can miss new prices until it reconnects | Bounded by the partition; the WARN says so |
| Postgres | down at startup | Flyway fails the start, as today | ADR-021 |
| Postgres | first load fails after Flyway passed | The start continues after `startup-timeout` with a WARN; calls are `CATALOG_NOT_LOADED` until a refresh succeeds | An answer without a cost beats no gateway |
| Catalog | empty | Every call is `NO_PRICE` | ADR-COST-01-001, -002 |
| A row that cannot be mapped | a bug | The refresh fails, the old snapshot stays, one ERROR | |
| Provider, Redis, broker | n/a | Not involved | |

**The refresher.** One coroutine on `Dispatchers.Default`, in a scope the bean owns and cancels in `destroy()`. An exception other than `CancellationException` is logged and the loop goes on. The first load runs in `SmartInitializingSingleton`, bounded by `startup-timeout`, so a call right after the start has its price. That is the second startup-only `runBlocking`, beside `TeamStoreWarmup`'s.

### Observability

- **Spans:** none. Pricing is a pure calculation, and ADR-023 gives spans to stages that do I/O or take a policy decision.
- **Logs:** INFO per price added, with its ID only. The refresher logs one WARN when refreshes start to fail and one INFO when they recover. The shared guard also logs its WARN, with the cause's class and SQLSTATE, for each failed operation, as it does for teams: one per interval during an outage.
- **Metrics:** for OBS-02, the age of the snapshot and unpriced calls by reason.
- **Never recorded:** keys, prompts, and a refused request's values. Prices are not secret, and still are not logged.

### Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.prices.store-timeout` | `1s` | One store operation. Positive, at most 10 s |
| `llmgw.prices.refresh-interval` | `30s` | The lag of a new price on other replicas. Positive, at most 5 m |
| `llmgw.prices.startup-timeout` | `10s` | The first load, attempts included. Positive, at most 2 m |

## 6. Reuse

- Patterns: [port-fake-proved-by-a-shared-contract-test](../knowledge/patterns/port-fake-proved-by-a-shared-contract-test.md), [one-error-funnel](../knowledge/patterns/one-error-funnel.md), [typed-core-with-json-extras](../knowledge/patterns/typed-core-with-json-extras.md) (a member is promoted when core must read it).
- Code: `StoreResult`, `Page` and `PageRequest`, imported from `.core.team` (moving them would touch every store file for no behaviour); `UuidV7Generator`, here with `Random.Default`, since a price ID is not a secret; `AdminRequestReader`'s RFC 3339 and unknown-member checks, made shared; `AdminResponseWriter`'s byte writing and list shape.
- Gotchas: [spring-jackson-encoder-logs-the-value-at-debug](../knowledge/gotchas/spring-jackson-encoder-logs-the-value-at-debug.md), [integration-test-suite-has-no-test-resources](../knowledge/gotchas/integration-test-suite-has-no-test-resources.md), [dynamic-property-source-superclass-registers-last](../knowledge/gotchas/dynamic-property-source-superclass-registers-last.md). Bugs: [usage-count-overflow](../knowledge/bugs/usage-count-overflow-gives-500-on-a-paid-answer.md), [team-store-timeout](../knowledge/bugs/team-store-timeout-resumes-on-default-executor.md), [tests that pass without the behaviour](../knowledge/bugs/gw-04-tests-pass-without-the-behaviour-they-name.md).
- ADRs: ADR-004, -005, -006, -014, -015, -016, -018, -020, -021, -022, -023, and ADR-024, proposed with this spec.

## 7. Execution plan

TDD: the named tests first, each seen red. Every step ends with `./gradlew test` green and no Docker.

- [x] **Step 1: money and the usage domain.** `RatePerToken`, `Cost`, `ServiceTier`, `BillingDetail`, `Usage.billing`, `RequestId.receivedAt`.
  Tests: `RatePerTokenTest`, `ServiceTierTest`, `RequestIdTest`.
- [x] **Step 2: lookup and calculation.** `ModelPrice`, `PriceCatalog`, `CostCalculator`.
  Tests: `PriceCatalogTest`, `CostCalculatorTest`.
- [x] **Step 3: the adapters report billing detail.** Both usage readers; the OpenAI response and chunk readers pass the parent node.
  Tests: `AnthropicUsageReaderTest`, `AnthropicStreamDecoderTest`, `OpenAiUsageReaderTest`, `OpenAiChunkReaderTest`; the existing response-body tests stay unchanged and green.
- [x] **Step 4: store.** Extract `StoreGuard` first, with the team store's tests green and unedited. Then `PriceStorePort`, `PriceStoreUnavailable` and its row, `InMemoryPriceStore`, `V2`, `PostgresPriceStore`. In the same commit `V1MigrationIntegrationTest` loses `there is exactly one migration, V1`.
  Tests: `ErrorReplyTest`, `InMemoryPriceStoreTest`, `PostgresPriceStoreIntegrationTest`, `V2MigrationIntegrationTest`, `PostgresPriceStoreFailureIntegrationTest`.
- [x] **Step 5: snapshot and wiring.** `PriceBook`, `PriceProperties`, `PriceConfiguration` (`CostCalculator` bean included), `PriceCatalogRefresher`. In the same commit `InMemoryPriceStoreWiring` in both app test source sets, or every context test would try a closed port for `startup-timeout`.
  Tests: `PriceBookTest`, `PriceCatalogRefresherTest`, `StartupFailureTest` cases.
- [x] **Step 6: admin API.** `PriceAdminService`, routes, reader, handler, writer.
  Tests: `PriceAdminServiceTest`, `PriceRouteTest`.
- [x] **Step 7: end to end and smoke.** `PostgresBackedTest` turns the real price store on; `tools/smoke/prices.sh`.
  Tests: `PricesEndToEndTest`, `PriceRefreshAcrossReplicasTest`, then the smoke run.
- [x] **Step 8: docs.** `systems/cost`, linked in CLAUDE.md, with "how to enter a price" and the known gap of section 2; ADR-024 into `DECISIONS.md` and a dated note on ADR-020; `er-prices` through `diagram-update`; glossary (`PriceCatalog` updated; price tier, unpriced call, pico-USD added); the pattern of ADR-COST-01-007 with its INDEX line; roadmap row, follow-up rows and Notes; the `gateway-smoke` skill's Cost line.

## 8. Tests

**Core unit (TDD):**
- `RatePerTokenTest`: `"3"`, `"0.0625"`, `"0"`, `"999999.999999"` to pico-USD and back; refused: `"1e2"`, `"-1"`, `"+1"`, `".5"`, `"1."`, `"01"`, `" 1"`, seven decimals, seven integer digits, non-ASCII digits, a string of 10 000 characters.
- `ServiceTierTest`: the pattern; `unrecognised` for anything outside it.
- `RequestIdTest`: `receivedAt` is the generator's `Clock` reading to the millisecond.
- `PriceCatalogTest`: before the first start is null; exactly at the start is the new row; a future row waits; equal starts give the later ID, whatever the list order; a withdrawn increase (a second row at the same future start); model case, a dated name and another provider do not match; tiers are separate; threshold: 100 000 tokens is the base row and 100 001 the higher one; a higher row not yet in effect falls back to the base; zero input uses the base.
- `CostCalculatorTest`: the worked example; one case per `UnpricedReason`; cached tokens are not also charged as input; no cached count means none; an unknown split with one rate, two equal rates and two different ones; an explicit zero rate is `Priced(0)`; reasoning tokens in `extras` change nothing; counts of `Long.MAX_VALUE` give `OVERFLOW`; the largest sum that fits is priced.
- `PriceBookTest`: null before a load; a failure keeps the last catalog; a slow load that began before an insert does not overwrite the newer one.
- `PriceAdminServiceTest`: default start is the clock's now; one microsecond earlier is refused; equal to now is accepted; the snapshot holds the row when `add` returns; a failed refresh still returns the stored row.
- `ErrorReplyTest`: the new row.
- `InMemoryPriceStoreTest : PriceStoreContract`: round trip with and without optional rates, microsecond truncation, paging, `loadAll` complete past one page, equal rows both kept, outage.

**Provider unit:** the 5-minute and 1-hour split; a split that does not add up, or is absent, is null with usage intact; a stream whose `message_delta` omits the split and tier keeps `message_start`'s; the tier table of section 4, one case per row; OpenAI write, audio and tier from a completion and from a usage chunk; `extras` equal to today's.

**`gateway-app`, `src/test`:**
- `PriceRouteTest`: every row of the member table; a JSON number for a rate; 405 with `Allow` on `PUT`, `PATCH`, `DELETE`; team key 401; `no-store`; paging; 503 from an unavailable store; `in_effect` true, false and null; no refused value in the body or the log.
- `PriceCatalogRefresherTest`, on virtual time: loads at each interval; an exception does not end the loop; one refresher WARN and one INFO per outage; `destroy()` ends it; a first load that never succeeds ends at the deadline and the start goes on.
- `StartupFailureTest`: each duration at `0s` and over its maximum, naming the property.

**Integration (Testcontainers):**
- `PostgresPriceStoreIntegrationTest : PriceStoreContract`, on its own database.
- `V2MigrationIntegrationTest`: the applied versions are exactly 1 and 2; the `CHECK` refuses a negative required rate and a negative optional one, and accepts null. The next migration extends this set.
- `PostgresPriceStoreFailureIntegrationTest`: a paused container gives `Failed` within the deadline.
- `PricesEndToEndTest`: `POST`, then the `CostCalculator` bean prices that model; a second context on the same database loads it at startup.
- `PriceRefreshAcrossReplicasTest`: two contexts through `isolatedGateway()` with a short interval; a price added on one reaches the other's calculator.
- `BlockHoundIntegrationTest` gains the two routes.

**Test wiring.** `InMemoryPriceStoreWiring` is conditional on its own property, `llmgw.test.price-store` (default `memory`), because `llmgw.test.team-store=cached` must keep a price fake. `PostgresBackedTest` sets it to `postgres`.

**Smoke scenarios (`gateway-smoke`),** `tools/smoke/prices.sh`, with `gateway-app` on `local`, the mock and compose Postgres. Prices are entered through the API, never SQL. Rows cannot be deleted, so scenarios use a model name unique to the run.

1. No key and a team key: 401 on both routes.
2. Seed invented prices for `mock-chat`, `mock-chat-mini`, `mock-embed` (`openai`) and `mock-claude` (`anthropic`, all five rates): 201, `in_effect` true. A function COST-02's script can source.
3. A JSON number, seven decimals, a past `effective_from`, an unknown member, an unknown provider: 400 with the right `param`.
4. A second price for one model: the first row's `in_effect` turns false, both rows are listed.
5. A price 3 s ahead: false, then true after 4 s with no other call.
6. `DELETE`, `PUT`, `PATCH`: 405, and the row is unchanged.
7. `PG_FAULT=1`, Postgres paused: both routes 503 `price_store_unavailable` within 1.5 s; a chat with a cached key 200; recovery after unpause; the stack restored as found.
8. A chat and a stream on both adapters: bodies and `usage` as before this item (the existing scripts pass).
9. Manual: prices survive a restart, and `in_effect` is right on the first `GET`.
10. Manual: two gateways, `LLMGW_PRICES_REFRESH_INTERVAL=3s`: a price added on one shows `in_effect` true on the other within 3 s.

**Eval (`ai-eval`):** n/a, no threshold, classifier or routing policy.

**Claims not yet run or read:**

| # | Claim | Basis | Settled by |
|---|---|---|---|
| U1 | Nothing in this spec has been compiled or run; signatures may shift | Plan only | Steps 1 to 7 |
| U2 | A `CHECK` with null optional rates passes, and one negative optional rate is refused | SQL three-valued logic, not run | `V2MigrationIntegrationTest` |
| U3 | A full load on `Dispatchers.Default` resumes with no blocking call | The team store's path passes; this dispatcher was not tried | `BlockHoundIntegrationTest` |
| U4 | `destroy()` runs before the R2DBC pool closes, so shutdown logs no failed refresh | Bean dependency order, not run | `PriceCatalogRefresherTest`, smoke 9 |
| U5 | A full load is cheap at realistic sizes, hundreds of rows | Estimate; no upper bound is enforced | Smoke, informational |
| U6 | OpenAI puts `service_tier` on the chunk that carries `usage` | The SDK's chunk type has the member; no live chunk seen | Live check, COST-05 |
| U7 | OpenAI's `cache_write_tokens` and `cached_tokens` do not overlap | A search summary of the vendor's guide; the SDK only calls the count "unadjusted". An overlap would undercount fresh input | COST-05 |
| U8 | Chat Completions writes cache only at the 30-minute lifetime | The SDK says `30m` is "currently the only supported value"; LiteLLM's map also lists a 12-hour write rate. If a 12-hour write exists there and an operator leaves `cache_write_long` empty, it is undercharged | COST-05 |
| U9 | Anthropic reports `inference_geo: "not_available"` for older models | From memory; the page read lists only `global` and `us`. If the value differs, those calls are unpriced, not wrong | GW-11 |
| U10 | OpenAI's own price list | Not readable in this session | The operator, on entering prices |

## 9. Success metrics

| Metric | Target | Measured by |
|---|---|---|
| Calls priced at a rate the provider did not report | 0 | `CostCalculatorTest`, one case per reason |
| Latency added to `/v1` | none: no request path changes but the usage readers | p50 against the last baseline, `chat-completions.sh` and `anthropic.sh` |
| A new price on another replica | within `refresh-interval` | smoke 10 |
| Time to 503 with a hung Postgres | at most 1.5 s | smoke 7 |

## 10. ADRs (local)

The contract other items depend on (unit, unpriced, key, request time) is proposed as ADR-024. These are the choices behind it and the ones local to this item. All are dated 2026-12-28.

### ADR-COST-01-001: No vendor prices in the repository
- **Context:** An empty catalog prices nothing until someone fills it in. Vendor prices change: one announced increase was cancelled before its date.
- **Options considered:**
  - A) Seed rows in the migration. Rejected: an applied migration is never edited, so a stale price would be permanent.
  - B) A bundled price file, or a fetch at startup, as LiteLLM does. Rejected: a third party's error becomes our bill, and LiteLLM documents an incident of exactly that kind. OpenAI's own page could not be read here to check such a file.
  - C) Start empty; operators enter prices through the API.
- **Decision:** C. Examples and tests use mock models with invented prices.
- **Consequences:** A new deployment reports `NO_PRICE` until prices are entered; the systems entry says so first. Buys: every price has an operator behind it.

### ADR-COST-01-002: Unpriced is a value with a reason
- **Context:** Any model name passes through the gateway, so a missing price is ordinary.
- **Options considered:**
  - A) Cost 0, as LiteLLM does for a model with no price. Rejected: unpriced looks free in every sum.
  - B) A nullable cost. Rejected: it cannot tell an empty catalog from a missing rate, and the operator's fix differs.
  - C) Refuse the call. Rejected: a catalog gap would become an outage.
  - D) A sealed result with an enum reason.
- **Decision:** D. An explicit rate of `"0"` is a price.
- **Consequences:** Every consumer handles two cases, and COST-03 decides how a budget treats the second. Buys: a gap is visible and says what to fix.

### ADR-COST-01-003: Integer pico-USD for rates and costs
- **Context:** Money is never `Double`. List prices go down to fractions of a cent per million tokens.
- **Options considered:**
  - A) Nano-USD per token. Rejected: a published price of 0.125 USD per million at half price is 62.5 nano.
  - B) `BigDecimal` and `numeric`. Exact, but every operation needs a scale and rounding rule, and equality depends on scale.
  - C) Pico-USD in a `Long`: one USD per million tokens is 1 000 000 pico-USD per token, so any price with six decimals is exact.
  - D) C for rates, with calls rounded to micro-USD. Rejected: a small embedding call rounds to 0, and rounding errors add up in sums.
- **Decision:** C for both. API input is a decimal string, since a JSON number may pass through a float in the client. Overflow gives `OVERFLOW`.
- **Consequences:** No rounding exists before display. Sums over many calls belong in Postgres `numeric`. A price finer than six decimals is refused; the research found one such real price, on a provider this gateway does not have. Buys: exact arithmetic with no rounding mode to get wrong.

### ADR-COST-01-004: What `Usage` must carry, and in which item
- **Context:** Cache reads cost between 0.025 and 0.1 of the input rate depending on the model, so they cannot be derived. Writes cost more than input, at two lifetimes. The Anthropic reader drops the split, and nothing typed says which tier served the call.
- **Options considered:**
  - A) Leave it to COST-02, with the calculator taking extra parameters. Rejected: COST-02 would have to carry them through `StreamSummary`, both outcomes and embeddings.
  - B) The calculator reads `Usage.extras`. Rejected: ADR-018 promotes a member core acts on, and the split and tier are not in `extras`.
  - C) A typed `Usage.billing` in this item.
- **Decision:** C. The calculator then has one real input and is tested against what adapters produce. An unknown split is `null`, not a guess.
- **Consequences:** Both adapters change, with no change to a reply. The `cache_creation_input_tokens` extra stays for clients. Buys: COST-02 adds no plumbing.

### ADR-COST-01-005: Service tier and long context are part of the row; the key is exact
- **Context:** The provider can serve a tier the client did not choose, at up to 2.5 times the price. Several current models charge the whole request more above 100 000 or 272 000 input tokens.
- **Options considered:**
  - A) Leave both out and price at the base rate. Rejected: silently wrong on the most expensive calls.
  - B) Leave both out, and detect them to report unpriced. It needs the same usage fields and a per-model limit to detect, and leaves those calls without a cost.
  - C) Two more columns in the key: one row per line of a vendor's price table.
  - D) Multipliers per tier. Rejected: they are not uniform across models or token kinds.
  - E) A nested long-context block inside a row. Keeps both bands in step, but needs five more rate columns and a second shape.
  - For names: F) strip dates or match patterns. Rejected: a dated snapshot can have its own price. G) An alias table. Rejected: a second row does the same job.
- **Decision:** C, with the exact provider and model of the `Deployment`, that is the name the client sent. A tier with no row is `NO_PRICE`, not the base price.
- **Consequences:** An operator who reprices a model must reprice its higher band too; the list shows both. When a vendor drops a band, the operator adds a row at that threshold with the base rates. When a vendor moves an undated name to a new snapshot at another price, the operator must add a row. RTE-01's aliases resolve to a deployment before pricing, so they need nothing here. Buys: every ledger row points at one flat price.

### ADR-COST-01-006: Append-only rows with a start; no back-dating
- **Context:** The price in effect at request time decides, and prices are announced ahead and sometimes withdrawn.
- **Options considered:**
  - A) Ranges with an exclusion constraint. Overlap is impossible, but it needs the `btree_gist` extension, a two-statement transaction to close one period and open the next, and an update of a stored row.
  - B) Start-only rows; the latest start wins, ties going to the later row. Overlap cannot be expressed, and a write is one insert.
  - Back-dating: C) allow it. Then the price of a past instant can change after calls were billed, and the catalog no longer explains the ledger. D) Refuse a start before now.
- **Decision:** B and D. A correction starts now. A scheduled price is withdrawn by a new row with the same start and the old rates.
- **Consequences:** Calls already priced wrong, or unpriced, stay so: this item offers no repair, and COST-03 owns any adjustment. A price cannot be ended, only superseded; one entered for a wrong name is harmless until that name is called. Buys: one-statement writes, no extension, and a stable answer for any past instant.

### ADR-COST-01-007: An in-memory snapshot of the whole catalog
- **Context:** `onEnd` of a stream cannot suspend, so a price lookup there cannot do I/O.
- **Options considered:**
  - A) A Caffeine cache per key, as for team keys. Rejected: a miss suspends, and during an outage a model not seen lately has no price.
  - B) Price later, in the ledger writer, from Postgres. Rejected: no cost for a response header, and it prejudges ADR-010.
  - C) The whole table in one immutable object, replaced every 30 s and after a local write.
  - D) C plus Postgres `LISTEN/NOTIFY`. Rejected: a held connection and a reconnect path, for a lag that scheduling a price ahead avoids.
- **Decision:** C, loaded before the server binds, with no maximum age.
- **Consequences:** The first periodic job in the gateway. For up to `refresh-interval` after an unscheduled change, other replicas charge the old price; the fix is to schedule changes ahead. The table must stay small enough to hold in memory. Buys: a lookup with no I/O and no failure.

### ADR-COST-01-008: Request time is the instant in the request ID
- **Context:** Nothing records when a request arrived, and a stream can run 30 minutes past a price change.
- **Options considered:**
  - A) Read the clock when the call ends. Rejected: it is not request time.
  - B) A new field on `RequestContext`, passed through core.
  - C) The millisecond timestamp in the gateway's UUIDv7.
- **Decision:** C, as `RequestId.receivedAt`. Clients see the ID as opaque; the gateway made it from its own `Clock`.
- **Consequences:** Every retry of one request has one price moment, and a redelivered event gives the same answer. A vendor may use its own instant at a boundary, a difference of the call's length. Buys: no new field, and a value that can be recomputed from any ledger row.

## 11. Log

Append-only, newest at the bottom.

### 2026-12-28: Plan
- **Who:** gateway-architect
- **Done:** this spec; ADR-024 and the follow-up rows drafted outside the tree, because another item is being committed from it.
- **Decisions:** ADR-COST-01-001 to -008. Read today: Anthropic's pricing and data-residency pages, the OpenAI and Anthropic Python SDK types, PostgreSQL 18's `btree-gist` page. The other references were read in the research pass, not again here. The OpenAI SDK contradicts the research on one point, a 12-hour cache write (U8).
- **Next:** step 1.

### 2026-12-28: Implementation started
- **Who:** orchestrator (`feature-loop`)
- **Done:** Spec reviewed and accepted as written; ADR-024 in `DECISIONS.md`, rows COST-04 and COST-05, roadmap row `[~]`.
- **Next:** Step 1.

### 2026-12-28: Steps 1 to 7
- **Who:** implementation subagent
- **Done:** Money, usage detail, lookup, calculation, both adapters, `V2` and the Postgres store, the snapshot with its refresh, the admin API, `tools/smoke/prices.sh`. The seed function is its own sourceable file, `tools/smoke/seed-prices.sh`, as `team-key.sh` is. Neither script has run against a gateway.
- **Decisions:** None beyond the spec. Read narrowly: a cache-write split that is only partly present is unknown (`null`); an unknown split with no write tokens needs no write rate; `above_input_tokens: null` and `service_tier: null` are refused, as only `effective_from` and the optional rates take null.
- **Claims:** U1 settled: it compiles and the tests pass. U2 settled by `V2MigrationIntegrationTest`. U3 settled for the admin routes over the fake (`BlockHoundIntegrationTest`) and for a full load on Postgres (`PricesEndToEndTest`), which runs on Reactor's `parallel` threads: BlockHound does not watch `Dispatchers.Default` in this setup, as a `Thread.sleep` planted in the refresh loop failed no test. The same call planted in `PriceBook.refresh` fails both. U4 settled in a test, `PriceCatalogRefresherTest`; smoke 9 is open. U5 not measured.
- **Next:** The smoke run, then step 8.

### 2026-12-28: Review findings
- **Who:** implementation subagent
- **Done:** Six findings fixed, each with a test seen red first. A refresh that throws after the insert no longer turns a stored price into a 500. `unrecognised`, and `default` for `openai`, are refused as tiers. `name` is checked before `expires_at` again. The refresher logs an `Error` before it ends the loop.
- **Decisions:** An OpenAI stream takes the last tier it reported when the usage chunk has none, `null` included, so U6 no longer decides whether a tier is seen. An Anthropic `cache_creation` split with no `cache_creation_input_tokens` is summed as the writes and counted in the input tokens, so `prompt_tokens` and `cache_creation_input_tokens` in the reply include it; a sum that does not fit omits usage. Half a split with no total still counts as no writes.
- **Next:** The smoke run, then step 8.

### 2026-12-28: Smoke and docs
- **Who:** `gateway-tester`, a docs subagent, orchestrator (`feature-loop`)
- **Done:** [Smoke run](../knowledge/runs/2026-12-28-smoke-prices.md): pass, two low findings, now row COST-06. Step 8: `systems/cost`, the `er-prices` diagram, the glossary, the snapshot pattern, the roadmap.
- **Claims:** U4 settled: 8 shutdowns with a 20 ms refresh logged no WARN or ERROR. U5 measured: a `POST`, reload included, has a p50 of 17 ms at 326 rows, 77 ms at 10 078 and 362 ms at 50 104; at 200 130 rows the load exceeds `store-timeout`. U6 to U9 are open (COST-05, GW-11).
- **Not exercised over HTTP:** `Usage.billing`, which no reply shows, and a price applied to a call, which waits for COST-02.
- **Next:** COST-02.
