---
id: COST-02
title: Per-call cost, usage events, idempotent ledger writer in Postgres
status: done   # not-started | in-progress | done | blocked | skipped
needs: [COST-01, FND-02]
owner: —
updated: 2026-12-28
references:
  - https://github.com/postgres/postgres/blob/REL_18_STABLE/doc/src/sgml/ref/insert.sgml
  - https://github.com/postgres/postgres/blob/REL_18_STABLE/src/test/regress/sql/insert_conflict.sql
  - https://github.com/pgjdbc/r2dbc-postgresql/blob/main/README.md
  - https://github.com/pgjdbc/r2dbc-postgresql/blob/v1.1.3.RELEASE/src/main/java/io/r2dbc/postgresql/codec/ArrayCodec.java
  - https://github.com/Kotlin/kotlinx.coroutines/blob/1.11.0/kotlinx-coroutines-core/common/src/channels/Channel.kt
  - https://github.com/apache/kafka/blob/4.2/clients/src/main/java/org/apache/kafka/clients/producer/KafkaProducer.java
  - https://github.com/apache/kafka/blob/trunk/docs/design/design.md
  - https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html
  - https://github.com/BerriAI/litellm/blob/main/litellm/proxy/db/spend_log_batching.py
  - https://github.com/BerriAI/litellm-docs/blob/main/docs/proxy/response_headers.md
  - https://github.com/spring-projects/spring-boot/blob/v4.1.2/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/web/graceful-shutdown.adoc
---

# COST-02: Per-call cost, usage events, idempotent ledger writer in Postgres

## 1. Context and goal

COST-01 can price a call, and no request path asks it to. VISION's pillar 4 wants every call to have a team, a trace and a cost in an append-only ledger, and its product teams want to see what they spend.

After this item every provider call that was billed, or may have been, leaves one row in Postgres with its team, model, tokens and exact cost, or the reason it has none. A client sees the cost of a priced call in the reply. COST-03 builds budgets and queries on these rows, and AGT-08 rolls them up per run.

Two rules shape the design. A client's call never waits for the ledger and never fails because of it. And, as in COST-01, **a wrong cost is worse than no cost**: a call whose tokens are not known gets a row that says so, never a guessed amount.

The item also settles [ADR-010](../DECISIONS.md#adr-010): events go from a bounded in-memory queue to Postgres in batches, with no broker (ADR-COST-02-001).

## 2. Scope

### In
- **Core:** `UsageEvent`, `CallMeter` (prices a call and reports it), the ports `UsageSink` and `UsageLedgerPort`, `UnpricedReason.USAGE_UNKNOWN`, `Cost.toUsd()`.
- **Infra:** migration `V3`, `PostgresUsageLedger`, `BufferedUsageSink`.
- **App:** wiring, `llmgw.usage-ledger.*`, the cost header, the cost on a stream's usage chunk.
- **Calls:** chat, streams and embeddings, with every ending: answered, failed, cancelled, crashed.
- **Tests:** an in-memory ledger wired like `InMemoryPriceStore`, a ledger contract, `tools/smoke/ledger.sh`.

### Out
- Reading the ledger over HTTP, sums, budgets, alerts, adjustments (COST-03). Operators read it with SQL until then.
- Retries and fallback (RTE-02). The key already has room for them.
- Cache hits (CACHE-01): a hit makes no provider call, so it has no row here. CACHE-01 decides whether savings are recorded.
- Metrics (OBS-02). The sink counts, and OBS-02 exports the counts.
- Audio rates and per-call fees (COST-04). The API key that made the call, and the agent run (AGT-08).
- Retention and partitioning. Section 5 says what the key allows.
- Removing Redpanda from the local stack: proposed row FND-08.

## 3. Acceptance criteria

- [x] An answered chat, stream or embedding leaves exactly one row, whose cost is the catalog price in effect at `RequestId.receivedAt` times the usage, to the pico-USD.
- [x] A call with no price leaves a row with tokens, a null cost and the reason. No row has both a cost and a reason, or neither.
- [x] A call the provider refused, or that was never sent, leaves no row: a stream refused before its first chunk above all.
- [x] A cancelled non-stream call, and a failure after which the provider may have billed, leave a row with no tokens and `usage_unknown`.
- [x] A stream cut after its first chunk leaves a priced row, flagged estimated unless the provider reported usage.
- [x] Appending the same event twice, in one batch or in two, leaves one row, unchanged. The key accepts several calls of one request.
- [x] A priced non-stream reply has `x-gateway-cost-usd`; the usage chunk of a stream that asked for usage has `llmgw.cost_usd` beside `usage_estimated`. An unpriced call has neither. Nothing else in a reply changes.
- [x] With Postgres hung, calls with a cached key answer as before, and their rows appear after it recovers.
- [x] An event is lost only as section 5 lists. Every loss but a killed process is counted and logged at ERROR.
- [x] A normal shutdown writes every queued event. With Postgres down it ends within `shutdown-timeout` and logs how many it lost.
- [x] `record` passes BlockHound on an event loop, with the queue empty and full.
- [x] `./gradlew test` passes with no Docker daemon.
- [x] `verify-gates` green (coverage: core ≥ 80%, overall ≥ 70%)
- [x] Smoke scenarios in section 8 pass (`gateway-smoke`), report in `docs/knowledge/runs/`
- [x] Eval: n/a, no threshold or classifier
- [x] Living docs updated (`docs-update`), including `systems/cost`

## 4. Contract

No new route. Two additions to `/v1` replies, both extensions under ADR-004: an OpenAI client that ignores unknown headers and members is unaffected.

| Reply | Where | Value |
|---|---|---|
| Chat, non-stream | header `x-gateway-cost-usd` | the cost of this call |
| Embeddings | header `x-gateway-cost-usd` | the cost of this call |
| Stream with `include_usage: true` | `llmgw.cost_usd` on the chunk that carries `usage` | the cost of the `usage` beside it |
| Stream without `include_usage` | nothing | the client did not ask for usage |
| Any error | nothing | |

- **Format:** a decimal string in USD, exact, in shortest form, with at most 12 decimals and no exponent: `"0.000891"`, `"0"`. A string because a JSON number may pass through a float in the client (ADR-024).
- **Absent means no cost is known.** It never means free: free is `"0"`. The reason is in the ledger, for the operator who can fix it.
- **Estimates:** the cost of an estimated usage is an estimate. The existing `x-gateway-usage-estimated` header and `llmgw.usage_estimated` member already say so.

```json
{"id":"chatcmpl-1","object":"chat.completion.chunk","created":1,"model":"mock-chat","choices":[],
 "usage":{"prompt_tokens":100,"completion_tokens":40,"total_tokens":140},
 "llmgw":{"usage_estimated":true,"cost_usd":"0.00052"}}
```

**One `llmgw` object.** `ChatChunkWriter` replaces the member today. It now builds one object: what the provider's chunk already had under `llmgw`, then the gateway's own names. `usage_estimated` and `cost_usd` are only ever the gateway's: a provider's value under either name is dropped, so an upstream gateway's cost cannot pass for ours. The object goes too if that empties it. A non-stream chat body follows the same rule through the same helper, `withGatewayMember`; the gateway adds nothing there, and a body with neither name is unchanged. An embeddings reply needs no rule: the adapter drops a provider's whole `llmgw` member (GW-05).

**Error row** (new, frozen by ADR-015 once shipped). No route returns it in this item; the ledger port needs the variant, and COST-03's queries will be its first use.

| Condition | Variant | Status | `type` | `code` | `message` |
|---|---|---|---|---|---|
| Ledger down, slow or pool exhausted | `UsageLedgerUnavailable` | 503 | `server_error` | `usage_ledger_unavailable` | `The gateway cannot reach its usage ledger. Include the request ID <id> if you report it.` |

## 5. Design

### Which calls get a row

One row per provider call that was billed or may have been. `CallMeter` decides, in this order:

| Ending | Row | Tokens | Cost |
|---|---|---|---|
| Answered, usage from the provider | `answered` | the provider's | priced, or its reason |
| Answered, usage omitted | `answered` | estimated | priced as an estimate |
| Stream with provider usage, however it ended | by outcome | the provider's | priced, or its reason |
| Stream that started, then failed, was cancelled or crashed, no provider usage | `failed`, `cancelled`, `crashed` | estimated from the text seen | priced as an estimate |
| Cancelled or crashed with nothing received: a non-stream call, or a stream before its first chunk | `cancelled`, `crashed` | null | `usage_unknown` |
| Failed with nothing received, and the provider may have billed | `failed` | null | `usage_unknown` |
| An embedding whose reply arrived but could not be read, because the gateway is stopping (`EmbeddingResult.Abandoned`) | `failed` | null | `usage_unknown` |
| Failed with nothing received, and nothing was sent or the provider refused | none | | |

The two "Failed with nothing received" rows are told apart by an exhaustive `when` over `ProviderFailure`:

| May have billed | Not billed |
|---|---|
| `UpstreamTimeout`, `UpstreamError`: the provider may have the call ([provider-adapters](../knowledge/systems/provider-adapters.md), transport failures) | `ModelNotFound`, `RejectedByProvider`, `UnsupportedByProvider`, `UpstreamAuthFailed`, `UpstreamRateLimited`, `UpstreamQuotaExhausted`, `ProviderUnavailable` |

A new variant does not compile until it is classified. `EmbeddingResult.Busy`, where nothing was sent, and everything refused before the service (401, bad body, budget) have no row. That an overloaded or rate-limited reply is not billed is this project's reading, not a vendor's statement (U8).

### Modules and ports

| Module | Package | Holds |
|---|---|---|
| `gateway-core` | `.gateway.core.cost` | `UsageEvent`, `UsageEventId`, `CallIndex`, `CallOperation`, `CallOutcome`, `MeteredCall`, `CallMeter`, `UsageSink`, `UsageLedgerPort`, `mayHaveBilled`, `Cost.toUsd()` |
| `gateway-core` | `.gateway.core.chat`, `.embedding` | both services take a `CallMeter`; `ChatOutcome.Answered.cost`, `EmbeddingOutcome.Answered.cost`, `ChatStreamEvent.Chunk.cost` |
| `gateway-core` | `.gateway.core.error` | `UsageLedgerUnavailable` and its row |
| `gateway-core` `testFixtures` | `.gateway.core.cost` | `InMemoryUsageLedger`, `UsageLedgerContract`, `RecordingUsageSink` |
| `gateway-infra` | `.gateway.infra.postgres` | `PostgresUsageLedger`, `UsageRows` |
| `gateway-infra` | `.gateway.infra.ledger` | `BufferedUsageSink`, `BufferedUsageSinkConfig` |
| `gateway-app` | `.gateway.app.config` | `UsageLedgerProperties`, `UsageLedgerConfiguration` |
| `gateway-app` | `.gateway.app.chat`, `.embedding`, `.request` | the header and the chunk member |

No new module and no new library. Versions in use come from the catalog and Spring Boot 4.1.2's BOM: `kotlinx-coroutines` 1.11.0, `r2dbc-postgresql` 1.1.3.RELEASE, `r2dbc-pool` 1.0.2.RELEASE, Spring 7.0.10.

```kotlin
// gateway-core, .gateway.core.cost

/** Which provider call of a request, from 0. RTE-02 gives each attempt the next one. */
@JvmInline value class CallIndex(val value: Int) { companion object { val FIRST = CallIndex(0) } }

data class UsageEventId(val request: RequestId, val call: CallIndex)

enum class CallOperation { CHAT, EMBEDDINGS }
enum class CallOutcome { ANSWERED, FAILED, CANCELLED, CRASHED }

/** What is known of a call before it ends. */
data class MeteredCall(
    val id: UsageEventId,
    val team: TeamId,
    val operation: CallOperation,
    val deployment: Deployment,
)

/** One provider call that was billed or may have been. Holds no text of a prompt or reply. */
data class UsageEvent(
    val call: MeteredCall,
    val outcome: CallOutcome,
    val responseModel: ModelName?,
    /** Null: nobody knows. Then [cost] is `Unpriced(USAGE_UNKNOWN)`. */
    val usage: Usage?,
    val cost: CallCost,
    val endedAt: Instant,
)

fun interface UsageSink {
    /** Does not suspend, block or throw: it runs on event loops and in cancelled coroutines. */
    fun record(event: UsageEvent)
}

/** Never throws for an outage: that is a `Failed` with `UsageLedgerUnavailable`. */
interface UsageLedgerPort {
    /** Adds the events whose ID is new, all or none, and returns how many those were. */
    suspend fun append(events: List<UsageEvent>): StoreResult<Int>
}

class CallMeter(
    private val calculator: CostCalculator,
    private val sink: UsageSink,
    private val clock: Clock,
) {
    /** For a stream's usage chunk. Records nothing. */
    fun price(call: MeteredCall, usage: Usage): CallCost
    fun answered(call: MeteredCall, usage: Usage, responseModel: ModelName?): CallCost
    fun failed(call: MeteredCall, failure: ProviderFailure)
    fun streamed(call: MeteredCall, summary: StreamSummary)
    /** Runs [block], and records a call that ends by cancellation or a bug. Catches neither. */
    suspend inline fun <T> metering(call: MeteredCall, block: () -> T): T
}
```

`UnpricedReason` gains `USAGE_UNKNOWN`. The calculator never returns it, only the meter does.

**In the services.** `ChatCompletionService.complete` and `EmbeddingService.embed` run the port call in `metering`, inside the traced stage so that a span that fails to end cannot record the call twice, and call `answered` or `failed` when the port returns. This is the hook a cancelled non-stream call lacks today. `metering` works like `trace.stage`: a `finally` that reads `isActive` and swallows nothing. `stream` calls `streamed` first in its `finally`, then ends the span, then runs `onEnd` even if the span's end threw: neither of the two can lose the event. The event is recorded before the reply is written, so a client that leaves during the write changes nothing.

`StreamTally` attaches the cost to a chunk that carries usage, through a `(Usage) -> CallCost` it is given. A provider that repeats cumulative usage on several chunks gets the matching cost on each, and the ledger has the last.

**What an event keeps.** `Usage.extras` is dropped. `model` and `responseModel` are kept if they are 1 to 256 visible ASCII characters, the form a price can have, and are `unrecognised` otherwise. That bounds an event in memory, and keeps out a NUL character, which Postgres `text` refuses. A priced row always has the exact model name, because nothing else can match a price.

### The buffered sink

`BufferedUsageSink` implements `UsageSink` over a `UsageLedgerPort`: a `Channel` with a fixed capacity and one writer coroutine in a scope the bean owns, on `Dispatchers.Default`.

1. `record` calls `trySend`, which "never suspends and never throws exceptions" (kotlinx.coroutines). A failure adds to a counter by reason, `buffer_full` or `closed`.
2. The writer waits for one event, takes what else is queued, up to 500, and appends the batch. There is no timer: a lone event is written at once, and batches form by themselves while an append is in flight.
3. `Ok`: add the inserted rows to `written`, and the rest to `duplicates`.
4. `Failed`, an outage: keep the batch and try again after 100 ms, doubling to 5 s, for as long as it takes. An append that timed out may have committed; the key makes the retry harmless.
5. An exception, which is a bug or a row Postgres refuses: append the batch's events one at a time. An event that fails alone is counted as `refused` and dropped, so one bad row costs one row and never the writer.
6. `close()`: stop accepting, let the writer finish the queue, wait at most `shutdown-timeout`, then cancel it and count what is left as `shutdown`.

The writer uses one connection at a time, so at most 1 of the pool's 10, and auth keeps the rest. `StoreGuard` bounds each append with `Mono.timeout`.

**Sizing.** Auth fails closed: once `auth.cache.ttl` (30 s) has passed in a full Postgres outage, every new call is a 503 ([auth-and-teams](../knowledge/systems/auth-and-teams.md), Failure behaviour). So an outage of any length adds about 30 s of new events, plus the calls already in flight. The default of 10 000 events holds 30 s at about 330 calls/s on one replica. At an estimated 0.6 KB per event, that is about 6 MB.

### Data

Postgres is the source of truth. The table is `usage_ledger`; the in-memory queue is transport and is never read. No Redis, no broker.

`V3__usage_ledger.sql`:

```sql
-- Append-only: one row per provider call that was billed or may have been. Money is pico-USD.
CREATE TABLE usage_ledger (
    request_id              uuid        NOT NULL,
    call_index              smallint    NOT NULL,
    team_id                 uuid        NOT NULL,
    operation               text        NOT NULL,
    outcome                 text        NOT NULL,
    deployment              text        NOT NULL,
    provider                text        NOT NULL,
    model                   text        NOT NULL,
    response_model          text,
    -- Null together when nobody knows the usage.
    service_tier            text,
    usage_estimated         boolean,
    input_tokens            bigint,
    output_tokens           bigint,
    -- Subsets of input_tokens. cache_write_long_tokens is null when the provider gave no split.
    cached_input_tokens     bigint,
    cache_write_tokens      bigint,
    cache_write_long_tokens bigint,
    audio_tokens            bigint,
    cost                    bigint,
    price_id                uuid,
    unpriced_reason         text,
    requested_at            timestamptz NOT NULL,
    ended_at                timestamptz NOT NULL,
    PRIMARY KEY (request_id, call_index),
    CONSTRAINT usage_ledger_cost_or_reason CHECK ((cost IS NULL) <> (unpriced_reason IS NULL)),
    CONSTRAINT usage_ledger_cost_needs_usage CHECK (cost IS NULL OR (input_tokens IS NOT NULL AND output_tokens IS NOT NULL)),
    CONSTRAINT usage_ledger_not_negative CHECK (
        call_index >= 0 AND input_tokens >= 0 AND output_tokens >= 0 AND cached_input_tokens >= 0
        AND cache_write_tokens >= 0 AND cache_write_long_tokens >= 0 AND audio_tokens >= 0 AND cost >= 0
    )
);
```

- **`requested_at`** is `RequestId.receivedAt`, the instant that chose the price. `ended_at` is the clock when the call ended.
- **`price_id`** names the `model_prices` row, whose rates never change, so a row can be recomputed. It is not a foreign key, and neither is `team_id`: a reference check would add lookups to every insert, and one failure would fail a batch. Rows of both tables are never deleted, and both values come from rows this gateway read.
- **Enum text** is written by exhaustive `when` in `UsageRows`, in lower case (`usage_unknown`), so renaming a Kotlin constant cannot change stored data.
- **No secondary index.** `request_id` is a UUIDv7, so the primary key is in time order: inserts go to its end, and a day is a range of it. COST-03 adds an index if its queries need one.
- **Partitioning later** by range of `request_id` keeps the key unique, since the partition column is part of it. Partitioning by `requested_at` would not.

Append, one statement with a fixed text whatever the batch size (ADR-021):

```sql
INSERT INTO usage_ledger (request_id, call_index, ...)
SELECT * FROM unnest(CAST(:request_id AS uuid[]), CAST(:call_index AS smallint[]), ...)
ON CONFLICT (request_id, call_index) DO NOTHING
```

`DO NOTHING` also covers two rows with one key inside the statement: PostgreSQL's own regression tests run that case. If arrays with null elements do not survive the driver (U2), the fallback is one multi-row `VALUES`: 500 rows of 22 columns is 11 000 parameters, under the protocol's 65 535.

### Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant S as Chat or embedding service
    participant M as CallMeter
    participant Q as BufferedUsageSink
    participant P as Postgres
    C->>S: call
    S->>S: provider call ends
    S->>M: answered / failed / streamed / cancelled
    M->>M: price at RequestId.receivedAt, no I/O
    M->>Q: record(event), trySend
    M-->>S: CallCost
    S-->>C: reply, x-gateway-cost-usd
    Note over Q,P: outside the request
    Q->>P: INSERT ... ON CONFLICT DO NOTHING, up to 500 rows
    P-->>Q: rows inserted
```

### Failure model

**Fail open.** The answer is already paid for, so refusing it over its bookkeeping helps nobody. Losses are possible, bounded and counted.

| Situation | Client | Ledger |
|---|---|---|
| Postgres down, hung or its pool exhausted | unaffected with a cached key; auth gives 503 after its TTL | Events wait in memory and are retried until it recovers. Nothing is lost while the queue has room |
| Queue full | unaffected | New events are dropped and counted, `buffer_full` |
| An append times out after it committed | unaffected | Retried; `ON CONFLICT` makes it count once |
| Postgres refuses a row, or the SQL is wrong | unaffected | That row is dropped and counted, `refused`; the rest are written |
| Catalog empty or not loaded | no cost in the reply | A row with tokens and the reason |
| Normal shutdown | in-flight calls get Boot's grace period first | The queue is written, for at most `shutdown-timeout` |
| Shutdown with Postgres down | as above | Lost after `shutdown-timeout`, counted, `shutdown` |
| A call that ends after `close()` | its connection is being cut | Lost and counted, `closed` |
| An `Error` ends the writer | unaffected | One ERROR says so. The queue is lost and counted as `shutdown`, later events as `closed`, until a restart |
| Process killed, or out of memory | the call fails | **Lost with no count:** what is queued and what is in flight. With Postgres healthy that is about one append's worth; during an outage it is the whole queue |
| Postgres down at startup | the gateway does not start | ADR-021 |
| Provider, Redis, broker | n/a | Not involved |

**What the ledger cannot see.** A killed process is the one silent loss. Traces show those requests, up to their own last second. Comparing the ledger with the provider's invoice is the final check; a sum below the invoice is also expected from `usage_unknown` rows.

**Cancellation.** The meter runs in `finally` blocks and never suspends, so it needs no `NonCancellable`. **Idempotency key:** (`request_id`, `call_index`). **Order at shutdown:** the web server stops first, in an earlier lifecycle phase; then the sink closes, before the ledger and the R2DBC pool it depends on.

### Observability

- **Spans:** none added. Pricing is a pure calculation. An append serves many requests and runs after them, so it has no request span to be a child of. The request ID joins a row to its trace.
- **Counters:** `BufferedUsageSink.stats()` gives `recorded`, `written`, `duplicates`, `waiting` and `lost` by reason. OBS-02 exports them. `duplicates` above 0 with no append timeout means two calls shared an index: a bug.
- **Logs:** never the request path's to write, except for `closed`; the writer coroutine reports.
  - ERROR `Usage events lost: reason={} lost={} sinceStart={}`, at most once a minute per reason, and once more at `close()` with anything not yet reported. From `close()` on the limit is off, so the `lost=` values add up to the count. ERROR because the ledger is then incomplete.
  - WARN when appends start to fail, INFO when they work again, with the time and the events that waited. `StoreGuard` adds its WARN per failed append, at most one every 5 s once the pause is at its longest.
  - ERROR with the class and SQLSTATE for a refused event, and its request ID.
- **Never recorded:** prompt, completion or embedding text, keys, `Usage.extras`, `x-client-request-id`, a driver's message.

### Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.usage-ledger.store-timeout` | `2s` | One append of up to 500 rows. Positive, at most 10 s |
| `llmgw.usage-ledger.buffer-size` | `10000` | Events held in memory. 1 000 to 1 000 000 |
| `llmgw.usage-ledger.shutdown-timeout` | `5s` | What the last writes may add to a shutdown. Positive, at most 30 s |

Constants in `BufferedUsageSink`: batch 500, pause 100 ms to 5 s, one loss line a minute. No public source gives these numbers; they are this project's judgment. A shutdown can now take the 30 s grace period, 5 s here and 3 s for tracing, which OPS-03 must allow for.

## 6. Reuse

- Patterns: [port-fake-proved-by-a-shared-contract-test](../knowledge/patterns/port-fake-proved-by-a-shared-contract-test.md); [explicit-trace-with-typed-stage-facts](../knowledge/patterns/explicit-trace-with-typed-stage-facts.md), whose inline `stage` helper `metering` copies; [cold-event-flow-commits-at-first-frame](../knowledge/patterns/cold-event-flow-commits-at-first-frame.md).
- Code: `CostCalculator`, `StoreGuard`, `StoreResult`, `Instant.stored()`, `StreamSummary`, `RequestId.receivedAt`; the shape of `PriceProperties`, `InMemoryPriceStoreWiring`, `PostgresBackedTest`, `replicaArguments`; `seed-prices.sh` and `team-key.sh`.
- Gotchas: [blockhound-does-not-watch-dispatchers-default](../knowledge/gotchas/blockhound-does-not-watch-dispatchers-default.md), [dynamic-property-source-superclass-registers-last](../knowledge/gotchas/dynamic-property-source-superclass-registers-last.md), [integration-test-suite-has-no-test-resources](../knowledge/gotchas/integration-test-suite-has-no-test-resources.md), [reactor-resource-factory-stop-disposes-global-http-resources](../knowledge/gotchas/reactor-resource-factory-stop-disposes-global-http-resources.md).
- Bugs: [team-store-timeout](../knowledge/bugs/team-store-timeout-resumes-on-default-executor.md), [reporting-span-exporter-logs-every-flap](../knowledge/bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md) (a success must not reset the once-a-minute limit), [silenced-batch-processor](../knowledge/bugs/silenced-batch-processor-logger-hides-dropped-spans.md), [tests that pass without the behaviour](../knowledge/bugs/gw-04-tests-pass-without-the-behaviour-they-name.md).
- ADRs: ADR-004, -005, -006, -010, -015, -016, -019, -020, -021, -022, -023, -024, and ADR-025, proposed with this spec.

## 7. Execution plan

Eight steps, one commit's worth each. TDD: the named tests first, each seen red. Every step ends with `./gradlew test` green and no Docker.

- [x] **Step 1: the meter (core).** `UsageEvent` and its types, `Cost.toUsd()`, `USAGE_UNKNOWN`, `mayHaveBilled`, `UsageSink`, `CallMeter`, `RecordingUsageSink`.
  Tests: `CostTest`, `BillabilityTest`, `CallMeterTest`.
- [x] **Step 2: the ledger (infra).** Start with U2, the array binding, because the append statement depends on it. Then `UsageLedgerPort`, `UsageLedgerUnavailable` and its row, `InMemoryUsageLedger`, `V3`, `PostgresUsageLedger`. In the same commit the version-set test moves from `V2MigrationIntegrationTest` to `V3MigrationIntegrationTest`.
  Tests: `ErrorReplyTest`, `InMemoryUsageLedgerTest`, `PostgresUsageLedgerIntegrationTest`, `V3MigrationIntegrationTest`, `PostgresUsageLedgerFailureIntegrationTest`.
- [x] **Step 3: the sink (infra).** `BufferedUsageSink` on virtual time over `InMemoryUsageLedger`.
  Tests: `BufferedUsageSinkTest`, `UsageSinkBlockHoundTest`.
- [x] **Step 4: the services and the wiring.** Both services take a `CallMeter`, with no default, as they take the trace. `UsageLedgerProperties`, `UsageLedgerConfiguration`, and `InMemoryUsageLedgerWiring` in both app test source sets, in one commit, or no context starts without Postgres.
  Tests: `ChatCompletionServiceTest`, `ChatCompletionServiceStreamTest`, `EmbeddingServiceTest`, `UsageLedgerRouteTest`, `StartupFailureTest` cases.
- [x] **Step 5: what a client sees.** The header on chat and embeddings; the tally's cost on the usage chunk; the merged `llmgw` object.
  Tests: `StreamTallyTest`, `ChatChunkWriterTest`, `ChatRouteTest`, `ChatStreamRouteTest`, `EmbeddingRouteTest`.
- [x] **Step 6: end to end, outage and shutdown.** `PostgresBackedTest` turns the real ledger on.
  Tests: `UsageLedgerEndToEndTest`, `UsageLedgerOutageIntegrationTest`, `UsageLedgerShutdownTest`, `UsageLedgerBlockHoundIntegrationTest`.
- [x] **Step 7: smoke.** `tools/smoke/ledger.sh`, then the run. The script is written and has not run.
- [x] **Step 8: docs.** `systems/cost`, with "how to read the ledger" and the list of losses; ADR-010's resolution and ADR-025 into `DECISIONS.md`; CLAUDE.md's Cost row; the ER, sequence and container diagrams through `diagram-update`; glossary (`LedgerEntry` becomes `UsageEvent`; call index and usage-unknown call added); a pattern entry `bounded-queue-then-idempotent-batch` with its INDEX line; roadmap rows and Notes; the `gateway-smoke` skill's Cost line.

## 8. Tests

**Core unit (TDD):**
- `CostTest`: 891 000 000 pico-USD is `0.000891`; 1 is `0.000000000001`; 0 is `0`; whole dollars have no point; `Long.MAX_VALUE` is exact.
- `BillabilityTest`: one case per `ProviderFailure`.
- `CallMeterTest`: one case per row of "Which calls get a row". The two that matter most: a stream with `started` false and `estimated` true that was rate-limited records nothing; the same stream after `UpstreamTimeout` records no tokens and `USAGE_UNKNOWN`. Also: provider usage on a stream that never started is priced; the price is the one at `receivedAt` although a newer one started before the call ended; `extras` are gone; a NUL, a space and 257 characters in a model give `unrecognised`; every `UnpricedReason` reaches the event; `metering` records a cancellation once, records a bug once, rethrows both, and adds nothing after an answer.
- `ChatCompletionServiceTest`, `EmbeddingServiceTest`: one event per call; a call cancelled while the port waits records `CANCELLED`; `Rejected` and `Busy` record what the table says.
- `ChatCompletionServiceStreamTest`: one event for each `StreamOutcome`; an `onEnd` that throws does not lose it; collecting is what records, so a flow never collected records nothing.
- `StreamTallyTest`: the usage chunk has a cost, provider usage and synthesised alike; no other chunk has one; the last cost equals the ledger's.
- `InMemoryUsageLedgerTest : UsageLedgerContract`: round trip of a priced, an unpriced and an unknown event, each optional column null and not; the same event twice in one append and in two gives one row and the right counts; a second event with the same ID and other values changes nothing; two call indexes of one request are two rows; an empty batch; 500 events; an outage.

**`gateway-infra`, `src/test`:** `BufferedUsageSinkTest`, on virtual time:
- a lone event is appended at once; events that arrive during an append go in the next batch; no batch is over 500;
- an outage keeps order and loses nothing, with pauses of 100 ms doubling to 5 s; an append that commits and then times out is written once;
- a full queue drops the new event and counts it, and `record` still returns at once;
- a bad event in a batch of three costs one row, and the next batch is written;
- `close()` writes the queue; with a dead ledger it ends at `shutdown-timeout` and counts batch and queue; `record` after it counts `closed`; closing twice is safe;
- `recorded = written + duplicates + lost + waiting` after each case;
- one loss line per minute per reason, and a success does not reset the limit; one WARN and one INFO per outage.

`UsageSinkBlockHoundTest`: 32 producers on `Schedulers.parallel()`, with the writer on the same scheduler because BlockHound does not watch `Dispatchers.Default`; 100 000 events with room, and again with a full queue. A `Thread.sleep` planted in `record` must fail it once, by hand.

**`gateway-app`, `src/test`:**
- `UsageLedgerRouteTest`: chat, stream and embedding over HTTP each leave one row with the authenticated team; 401, 400 and a rate-limited provider leave none; a ledger outage changes no status, header or body.
- `ChatRouteTest`, `EmbeddingRouteTest`: the header when priced, absent when not, `0` when free, absent on an error.
- `ChatChunkWriterTest`: cost alone, estimate alone, both in one object, neither; a provider's `llmgw` member survives beside them; its `cost_usd` does not, priced or not.
- `ChatStreamRouteTest`: with `include_usage` the cost is on the usage chunk only; without it the frames are byte-equal to today's.
- `BlockHoundIntegrationTest`: the existing 2000 chats, embeddings and streams also leave 2000 rows each in the fake.
- `StartupFailureTest`: each property at 0 and over its maximum, naming the property.

**Integration (Testcontainers):**
- `PostgresUsageLedgerIntegrationTest : UsageLedgerContract`, on its own database, plus quotes, commas, braces, a backslash and the word `NULL` in a model name.
- `V3MigrationIntegrationTest`: the applied versions are exactly 1, 2 and 3; each `CHECK` refuses its violation and accepts null optional columns.
- `PostgresUsageLedgerFailureIntegrationTest`: a paused container gives `Failed` within the deadline.
- `UsageLedgerEndToEndTest`: prices entered through the API; chat, stream and embedding on both adapters; the row's cost equals the header's and the hand-computed one; a cancelled stream and a cancelled non-stream call.
- `UsageLedgerOutageIntegrationTest`, with a private container: pause, calls with a cached key succeed in the usual time, unpause, every row is there once.
- `UsageLedgerShutdownTest`, through `isolatedGateway()`: 200 calls, then close; the table has 200 rows. Again with the container paused before the close: it ends within `shutdown-timeout` plus 2 s, with one ERROR holding the count.
- `UsageLedgerBlockHoundIntegrationTest`: the real append with the writer on `Schedulers.parallel()`.

**Test wiring.** `InMemoryUsageLedgerWiring` is a `@Primary` fake conditional on `llmgw.test.usage-ledger`, default `memory`; `PostgresBackedTest` and `replicaArguments` set it to `postgres`. `BufferedUsageSink` is the real one in every context.

**Smoke scenarios (`gateway-smoke`),** `tools/smoke/ledger.sh`, with `gateway-app` on `local`, the mock and compose Postgres. Prices come from `seed_prices`. The script reads the ledger with `docker compose exec -T postgres psql`, SELECT only, by the reply's `x-request-id`, and polls for up to 5 s.

1. A chat on `mock-chat`: one row, `answered`, the team that called; the tokens are the body's; the cost computed in the shell from the body and the seeded rates equals the row's and `x-gateway-cost-usd`.
2. The same on `mock-claude`, and an embedding on `mock-embed` with 0 output tokens.
3. A stream with `include_usage`: `llmgw.cost_usd` on the usage chunk equals the row. Without it: no `llmgw` in any frame, and a priced row all the same.
4. A model unique to the run, with no price: 200, no cost header, a row with tokens and `no_price`.
5. Usage omitted by the provider: `usage_estimated` and `cost_usd` in one `llmgw` object, and a priced row flagged estimated.
6. A provider 429 on a chat and on a stream: 429 to the client, and no row.
7. A stream cut by the client after its first frames: one row, `cancelled`, estimated, priced.
8. A non-stream call whose client gives up while the mock waits: one row, `cancelled`, `usage_unknown`, no tokens.
9. 200 calls at concurrency 16: 200 rows, 200 distinct request IDs.
10. `PG_FAULT=1`, Postgres paused for 5 s: chats with a cached key give 200 in their usual time; after unpause each has one row; the sink logs one WARN and one INFO, beside `StoreGuard`'s WARNs, and no ERROR; the stack restored as found.
11. No canary text of a prompt or completion in the table or the gateway's log.
12. Manual: 200 calls, then an immediate SIGTERM: 200 rows. Again with Postgres stopped: the gateway ends within `shutdown-timeout` plus its usual time, with one ERROR that gives the count.
13. Manual: 200 calls, then SIGKILL at once: the report states how many rows are missing. Informational.
14. The existing scripts pass, and the added p50 is reported against the last baseline.

**Eval (`ai-eval`):** n/a, no threshold, classifier or routing policy.

**Claims not yet run or read:**

| # | Claim | Basis | Settled by |
|---|---|---|---|
| U1 | Nothing in this spec has been compiled or run; signatures may shift | Plan only | Steps 1 to 6 |
| U2 | `r2dbc-postgresql` 1.1.3 binds arrays of `uuid`, `text`, `smallint`, `bigint`, `boolean` and `timestamptz` with null elements, and escapes text | Its README lists array support; its `ArrayCodec` writes `NULL` for a null element and always uses the text format. Whether the text delegate quotes special characters, and whether an `Instant` array has an encoder, was not found in the source read | First task of step 2; the fallback is in section 5 |
| U3 | `trySend` takes no lock BlockHound reports, waking the writer included | Its KDoc says it never suspends; blocking was not measured | `UsageSinkBlockHoundTest` |
| U4 | The sink closes after the web server stops and before the pool closes | Boot stops the server in the earliest `SmartLifecycle` stop phase (its docs); destruction follows bean dependencies | `UsageLedgerShutdownTest`, smoke 12 |
| U5 | A stream cut by the end of the grace period reports before the sink closes | Not known. If not, it is counted as `closed` | `UsageLedgerShutdownTest` |
| U6 | An event is about 0.6 KB in memory | Estimate from its fields | Not planned; the 256-character cap bounds it |
| U7 | OpenAI and Anthropic bill a non-stream call whose client left | Only posts on OpenAI's community forum, which mostly say yes, seen as search summaries; no vendor page found. The design does not depend on it | COST-05, GW-11 |
| U8 | 429, 503, 529 and other refusals are not billed | This project's reading; no vendor page found | The provider's invoice |
| U9 | LiteLLM writes spend rows from a bounded in-memory queue to Postgres in batches | Its `spend_log_batching.py` read today; it drops the oldest rows over a byte budget | Prior art only |

## 9. Success metrics

| Metric | Target | Measured by |
|---|---|---|
| Ledger cost against the hand-computed cost | equal to the pico-USD | `UsageLedgerEndToEndTest`, smoke 1 to 3 |
| Rows per billed call | exactly 1 | smoke 9, `UsageLedgerShutdownTest` |
| Events lost with Postgres healthy, a normal shutdown included | 0 | smoke 9 and 12 |
| Latency added to `/v1` | inside the noise of the last baseline at p50 | smoke 14; OPS-01 for p99 |
| Reply time of a cached-key call with Postgres hung | as before the outage | smoke 10 |

## 10. ADRs (local)

The resolution of ADR-010 and the contract other items depend on (what a row is, its key, unknown usage) are proposed for `DECISIONS.md` as ADR-010's decision and ADR-025. These are the choices behind them. All are dated 2026-12-28.

### ADR-COST-02-001: A bounded queue and batched inserts, with no broker
- **Context:** ADR-010 left open how an event reaches the ledger, which is a Postgres table in every option. The request path may not wait. The stack runs Redpanda only so that this choice could be made. The gateway already depends on Postgres for auth, and refuses every new call about 30 s into a full outage.
- **Options considered:**
  - A) Produce to Kafka from a bounded buffer, and consume into Postgres. This was the starting preference.
  - B) An outbox table in Postgres, polled by a writer.
  - C) A bounded in-memory queue and batched, idempotent inserts straight into the ledger.

  | | A: Kafka | B: outbox | C: batched insert |
  |---|---|---|---|
  | On the request path | `trySend`. `KafkaProducer.send` itself can block up to `max.block.ms`, so it needs its own thread | An awaited insert per call, or the same queue as C | `trySend` |
  | Postgres down | The broker holds events for as long as its retention | Cannot write: same as C, or the call waits | Events wait in memory, up to the queue's size |
  | Broker down | Events wait in memory, then are lost: C's weakness, moved | n/a | n/a |
  | JVM killed | Loses the producer's buffer: milliseconds | Awaited: loses calls in flight. Queued: as C | Loses about one append; during an outage, the whole queue |
  | Shutdown | Flush, bounded | Nothing, or as C | Flush, bounded |
  | Delivered twice | Yes, by redelivery: needs the key | Yes, by the relay: needs the key | Yes, after a timeout: needs the key |
  | To operate | A broker, a topic, its retention and schema, a consumer group and its lag, poison messages | A second table, a poller, clean-up | One coroutine |
  | VISION | More to run for "self-hostable" and "one command"; readers other than the ledger become possible | Adds a write to the 15 ms budget if awaited | One less service, and the same latency as A |

- **Decision:** C.
  - **Against A:** its one real advantage is to outlast a Postgres outage, and the gateway does not. After `auth.cache.ttl` there are no new calls to record, so the events an outage can add are bounded, and a 6 MB queue holds them at 330 calls/s. A buys durability in two cases, a queue that overflows and a process killed during an outage, at the price of a broker in every deployment. No roadmap item reads the events from anywhere but the ledger.
  - **Against B:** an outbox makes an event atomic with a business row. There is none here: the provider call has already happened. An insert into an outbox costs what the insert into the ledger costs, in the same database, and then needs a relay.
- **Consequences:** The loss window is the queue, and section 5 states each loss. The writer shares the pool, one connection at a time. `UsageSink` hides the transport, so a producer can replace the queue with no change to core. **Look at A again** when a second system must consume the events, when the ledger moves to its own database, or when auth stops depending on Postgres. Redpanda, `SharedRedpanda` and `kafka-clients` have no user left and go with FND-08. Buys: fewer moving parts and nothing added to the hot path.

### ADR-COST-02-002: The key is the request ID and the call's index in it
- **Context:** The contract says idempotent by request ID. RTE-02 can make several billed calls for one request, GRD-04 a repair call, CACHE-02 an embedding before a chat.
- **Options considered:**
  - A) The request ID alone. Rejected: the second billed attempt would be dropped as a duplicate.
  - B) One row per request that sums its attempts. Rejected: attempts can have different models and prices, so the row could not name its price, and adding to it means updating an append-only table.
  - C) A fresh ID per event. Rejected: it survives redelivery, but code that reports one call twice gets two rows, and the ID says nothing about the request.
  - D) (`request_id`, `call_index`), numbered by the code that makes the calls.
- **Decision:** D. Every call in this item is index 0.
- **Consequences:** An item that adds a provider call to a request must number it and meter it. Two calls with one index lose the second, which `duplicates` shows. The cost of a request is a sum over a prefix of the primary key. Buys: a retry of the writer is harmless, and RTE-02 needs no migration.

### ADR-COST-02-003: A call whose usage nobody knows is a row with no tokens
- **Context:** A cancelled non-stream call, or one that timed out, may be billed, and today nothing records it. The gateway knows the size of its input and nothing of its output.
- **Options considered:**
  - A) No row. Rejected: the gap between ledger and invoice would have no trace.
  - B) Price the estimated input with 0 output. Rejected: it is a lower bound that looks like a cost, and output is usually the larger part.
  - C) Let the provider call finish after the client leaves, to read its usage. Rejected: it spends money for nobody and reverses GW-01's rule that a cancelled caller cancels the upstream call.
  - D) A row with null tokens and the reason `usage_unknown`.
- **Decision:** D, for a cancellation, a crash, `UpstreamTimeout` and `UpstreamError` with nothing received. A refusal has no row.
- **Consequences:** The refused-stream trap is closed by one rule: an estimate counts only for a stream that started. Some `usage_unknown` rows are calls that were never billed or never sent, such as one cancelled while it waited for a connection. COST-03 counts them beside a sum, never inside it. An Anthropic stream cancelled early still uses the estimate for its input, although `message_start` held the real count. Buys: every possibly billed call can be found.

### ADR-COST-02-004: Core meters, once, inside the service
- **Context:** The cost is needed in the reply and in the ledger. The handlers see answers, but not a cancelled non-stream call.
- **Options considered:**
  - A) The handlers price and record. Rejected: three places, and a cancelled call still has no hook.
  - B) A decorator around the ports. Rejected: it sees neither the estimate nor the started flag, and RTE-02's loop sits above it.
  - C) A `CallMeter` that the services call beside the trace.
- **Decision:** C. The meter returns the cost it recorded, so header and row cannot differ.
- **Consequences:** Both services gain a constructor parameter with no default, so forgetting it does not compile. RTE-02 calls the meter once per attempt inside its loop. Buys: the rules are pure core, tested with no Spring and no database.

### ADR-COST-02-005: Cost in a header, and beside the usage of a stream
- **Context:** CLI-01 shows a cost per call. Headers are fixed before a stream has a cost.
- **Options considered:**
  - A) Ledger only, read later. Rejected: no query API exists before COST-03.
  - B) An HTTP trailer. GW-02 already ruled trailers out.
  - C) A header on non-streams, and a member of `llmgw` on the usage chunk, as LiteLLM returns a cost header and OpenRouter a cost in the body.
  - For an unpriced call: D) send the reason. Rejected: it is the operator's to fix, and one more name to freeze.
- **Decision:** C, and nothing for an unpriced call. The usage chunk is sent only to a client that asked for usage.
- **Consequences:** A stream without `include_usage` has no cost in band. A cost shown in USD is the provider's list price as the operator entered it; there is no markup. Buys: a client gets the cost with no second request.

### ADR-COST-02-006: The writer retries forever and drops the newest event when full
- **Context:** The queue is the only copy of an event until it is written.
- **Options considered:**
  - A) Give up on a batch after some attempts. Rejected: it loses events while there is still room for them.
  - B) Drop the oldest when full, as LiteLLM does. No event is worth more than another here, and a `Channel` that drops the oldest does not report it as a failed send.
  - C) Write what does not fit to a local file. Rejected: a second store, with its own replay and clean-up, for a case the sizing makes rare.
  - D) Keep retrying, and drop and count the newest.
- **Decision:** D.
- **Consequences:** Order is kept. The hole left by an overflow is one interval in time, which the ERROR lines date. Buys: every loss while the process lives has exactly one counter.

## 11. Log

Append-only, newest at the bottom.

### 2026-12-28: Plan
- **Who:** gateway-architect
- **Done:** this spec; the resolution of ADR-010, ADR-025 and the roadmap rows drafted outside the tree, because COST-01 is not committed yet.
- **Decisions:** ADR-COST-02-001 to -006. Read today: the PostgreSQL 18 `INSERT` page and its conflict tests, the r2dbc-postgresql README and codecs, kotlinx.coroutines' `Channel`, the `KafkaProducer` Javadoc, Spring Boot's graceful shutdown page, LiteLLM's `spend_log_batching.py`. The Kafka design page, the outbox page and LiteLLM's header page were read in the research pass, not again here; the outbox page only as a search summary.
- **Next:** the user's answers on the broker and on the two public names, then step 1.

### 2026-12-28: Implementation started
- **Who:** orchestrator (`feature-loop`)
- **Done:** Spec reviewed and accepted as written; ADR-010 settled and ADR-025 added in `DECISIONS.md`; roadmap row `[~]`; row FND-08.
- **Decisions:** The names `x-gateway-cost-usd` and `llmgw.cost_usd` follow ADR-004's convention, so they need no separate answer. Whether v1 keeps a broker is the user's question in FND-08 and blocks no step.
- **Next:** Step 1.

### 2026-12-28: Steps 1 to 7
- **Who:** implementation subagent
- **Done:** The meter, `V3` and the Postgres ledger, the buffered sink, both services, the header and the chunk member, the outage and shutdown tests, `tools/smoke/ledger.sh`. The script has not run against a gateway; only its syntax and its arithmetic were checked. `streaming.sh` and `live-openai.sh` expected no `llmgw` member on a usage chunk, or an exact one, which a priced model now breaks: they look for `usage_estimated` instead.
- **Decisions:** No ADR changed. Four departures from section 5:
  - `metering` runs inside the traced stage, not around it. Around it, a span that fails to end after an answer would record the call a second time under the same key.
  - `PriceStoreUnavailable` and `UsageLedgerUnavailable` share a sealed parent, `CostStoreFailure`, because one more branch put `toReply` over detekt's limits. No reply changed.
  - The sink is four classes in `.ledger` (`BufferedUsageSink`, `LedgerWriter`, `SinkCounts`, `LossCounter`), for the same limits.
  - The shutdown test allows 2 s more than section 8 says. `isolatedGateway` always waits 2 s for its own event loops: a close with Postgres healthy took 2.0 s, and one with it hung and `shutdown-timeout` at 2 s took 4.1 s.
- **Read narrowly:** A `CancellationException` that is not the writer's own is a refusal of its event, so it cannot end the writer in silence; this suppresses one detekt rule in `LedgerWriter.store`. If an `Error` ends the writer, the queue is counted as `shutdown`, later events as `closed`, and one ERROR says so. The gateway's names are dropped from a provider's `llmgw` member on every chunk, asked for usage or not; the member goes too if that empties it. A non-stream body is not covered by section 4, so a provider's `llmgw` member there still passes through unchanged.
- **Claims:** U1 settled: it compiles and the tests pass. U2 settled, no fallback needed: arrays of all six types bind with null elements, `Instant` included, and quotes, commas, braces, a backslash and the text `NULL` come back unchanged (`PostgresUsageLedgerIntegrationTest`). U3 settled by `UsageSinkBlockHoundTest`: 32 threads, with room and with a full queue, the writer on a watched thread too, and `record` after `close()`; a `Thread.sleep` planted in `record` failed all three tests. U4 settled by `UsageLedgerShutdownTest`: 200 of 200 rows after an immediate close; with the sink's destroy method removed it fails. U5: in both runs whose counts were printed, a stream cut by a 1 s grace period had its row; the test also accepts `closed`, since nothing guarantees the order. U6 not measured.
- **Found:** A connection the server ends during an append reaches the writer as an outage, so it is retried, not refused (`PostgresUsageLedgerFailureIntegrationTest`).
- **Next:** The smoke run, then step 8.

### 2026-12-28: Review findings
- **Who:** implementation subagent
- **Done:** Every loss from `close()` on is logged. A span that fails to end costs a stream neither its event nor `onEnd`. A Postgres deadlock is retried. An embeddings reply lost to a shutdown leaves a `failed` row with `usage_unknown`. A provider's `usage_estimated` and `cost_usd` are dropped from non-stream chat bodies. `ledger.sh` scenario 8 polls the mock's journal; the script has still not run against a gateway.
- **Decisions:**
  - `EmbeddingResult.Abandoned` is the new port result for a request that was sent and whose reply the gateway dropped. The client gets the 503 `Busy` gives. The row's outcome is `failed`: the caller did not leave and there is no bug.
  - A deadlock in the team and price stores is now their 503, not a 500. Their writes are single statements, rolled back, so "stored nothing" holds.
  - Section 4 now covers non-stream bodies, which replaces the last sentence of "Read narrowly" above. Embeddings needed no change: `OpenAiEmbeddingReader` skips a provider's `llmgw`, and `EmbeddingList` refuses one.
- **Accepted:** the driver reports an SQLSTATE it does not know (53100, 57014, P0001, XX000) as a resource failure, so `StoreGuard` calls it an outage and the writer retries without end. Most of these are passing states of the server, a retry loses nothing where a refusal would, and `usage_ledger` has no trigger that could raise one for a single row. Should one row always raise one, the queue behind it fills and the `buffer_full` ERROR shows it.
- **Next:** The smoke run, then step 8.

### 2026-12-28: Smoke and docs
- **Who:** `gateway-tester`, a docs subagent, orchestrator (`feature-loop`)
- **Done:** [Smoke run](../knowledge/runs/2026-12-28-smoke-ledger.md): pass with findings. Step 8, with section 5 corrected to the code on `metering`, `Abandoned` and a writer ended by an `Error`.
- **Section 9, missed and accepted:** the latency target asks for "inside the noise". The added p50 was 0.03 to 0.12 ms, slower in 8 of 8 comparisons, with p95 up 0.18 to 0.52 ms. That is small beside VISION's 15 ms, which is a p99 target this run did not measure. The cause was not isolated, and one sequential client is the case that batches least. OPS-01 measures it under load.
- **Accepted:** a provider's `llmgw` member that is not an object passes through unchanged. It has no `cost_usd` member to be read as the gateway's.
- **Not seen in the smoke:** `buffer_full`, `closed` and `refused` losses, which only tests cover.
- **Next:** RL-01.
