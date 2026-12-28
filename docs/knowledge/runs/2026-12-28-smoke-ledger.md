---
id: runs/2026-12-28-smoke-ledger
type: run
kind: smoke
title: Per-call cost and usage ledger end to end against compose Postgres and mock-provider - V3 on an existing database, shutdown, kill, outages past the auth TTL, a provider's own cost, latency against HEAD; first real run of ledger.sh
status: active
build: 4e78cdb + uncommitted COST-02
area_tested: "COST-02 usage ledger, cost header and llmgw.cost_usd, migration V3 on a database with data, SIGTERM and SIGKILL, Postgres paused and stopped; tools/smoke/ledger.sh first real run; regression of chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, auth.sh, tracing.sh, prices.sh"
verdict: pass-with-findings
tags: [smoke, cost-02, ledger, migration, postgres-outage, shutdown, sigkill, latency, canary, regression]
related: [systems/cost, systems/local-stack, systems/mock-provider, runs/2026-12-28-smoke-prices, runs/2026-12-28-smoke-tracing]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - tools/smoke/ledger.sh
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/BufferedUsageSink.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ledger/LedgerWriter.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V3__usage_ledger.sql
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/chat/GatewayMember.kt
---

## What was run

- Stack: `deploy/compose.yaml`, 7 services, already up. `gateway-app` (profile `local`) and `mock-provider`, boot jars on JDK 25, one Linux host with 4 cores. No real provider.
- "HEAD" is a gateway built from commit 4e78cdb in a temporary worktree, now removed.
- Calls whose number matters came from a Python client that kept every `x-request-id`; rows were counted by those IDs, SELECT only.
- Mid-shutdown streams: 20 of 5 s and 40 of 75 s (half `mock-chat-mini`, half `mock-claude`), plus 5 non-stream calls on a mock that hangs; SIGTERM 2 s after they started.
- The long outage: 4 clients in a loop on one key, Postgres away for 75 s, once paused and once stopped. `auth.cache.ttl` is 30 s.
- The mock cannot send an `llmgw` member, so a stub on port 8092 did, with `cost_usd: "999.99"`, `usage_estimated: true` and the same values as `x-gateway-*` response headers.
- Latency: both builds up together, one keep-alive connection each, 5000 warm-up calls, then 16 alternating blocks of 200 sequential chats per build. Four rounds, both start orders, new processes each time. The control is the same run with HEAD on both ports.

## Results

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `stack-check.sh`, before and after | 12 PASS | 12 PASS, twice | pass |
| V3 on the existing database | applied once, data kept | version 3 applied once, in 29 ms, still one history row after more than 20 later starts; all 62 teams, 73 keys and 70 prices that existed are unchanged, right after V3 and at the end | pass |
| HEAD started on the V3 schema | not specified | starts and serves, with one Flyway WARN that the schema is newer | info |
| `ledger.sh`, scenarios 1 to 9 and 11 | all pass | 44 PASS, 0 FAIL | pass |
| `ledger.sh`, `GATEWAY_LOG` and `PG_FAULT=1`, adds 10 | all pass | 52 PASS, 0 FAIL, twice | pass |
| Scenario 12: 200 calls, immediate SIGTERM | 200 rows | 200, 200, 200; exit in 2.36 to 2.38 s | pass |
| Scenario 12, Postgres stopped | bounded exit, losses logged | exit in 7.47 s; 0 rows; one ERROR, `reason=shutdown lost=200` | pass |
| Scenario 12, Postgres paused | same | exit in 7.36 s; 0 rows; one ERROR, `lost=200` | pass |
| Open streams at SIGTERM, Postgres healthy | one row each, or counted | exit in 32.5 s. 20 short streams ended in `[DONE]`, `answered`; 40 cut at the 30 s grace, `cancelled`, estimated, priced; 5 hung calls `failed`, `usage_unknown`. 65 of 65 rows, no loss | pass |
| Same, Postgres stopped | losses logged | exit in 37.5 s; 0 of 65 rows; one ERROR, `lost=65` | pass |
| Scenario 13: 200 calls, then SIGKILL | informational | missing rows: 0, 3 and 3 of 200, and no log line | info |
| 75 s outage, paused | every accepted call once | 1517 calls got 200 and have 1517 rows; 176 got 503 and have none; 1063 events waited; one WARN, one INFO, no loss | pass |
| 75 s outage, stopped | same | 1564 and 1564; 1885 got 503 and have none; 1028 waited; one WARN, one INFO, no loss | pass |
| First 503 in both | about 30 s after the key was cached | 29.5 s into the run | pass |
| A provider's own `llmgw.cost_usd`, `usage_estimated` and `x-gateway-*` headers | never reach the client | absent on non-stream, stream with and without `include_usage`, and embeddings, for priced, unpriced and estimated calls; the provider's other `llmgw` members are kept | pass, finding 2 |
| Unpriced model | no cost anywhere | no header, no `cost_usd`; row `no_price` | pass |
| All 101,329 priced rows, recomputed in SQL | tokens times rates, newest price at `requested_at` | see below | pass |
| Regression, default timeouts, web log at TRACE | 0 FAIL | tracing 38, chat 104, streaming 64, anthropic 227, embeddings 240 PASS | pass |
| Regression, `PG_FAULT=1` | 0 FAIL | auth 40, prices 45 PASS | pass |
| Regression, `HANG=1` | 0 FAIL | chat 106, streaming 68, anthropic 229, embeddings 243 PASS | pass |
| Added p50 against HEAD | inside the noise | `mock-chat` +0.03 to +0.12 ms, `mock-claude` +0.03 to +0.07 ms | finding 1 |
| Secrets in the gateway logs, two gateways at web TRACE | 0 | 0 for the admin key, HMAC secret, provider key, any `llmgw_` key, any `Bearer` value | pass |
| Canary text of a prompt or completion | 0 in the log and the ledger | 0. Nine TRACE lines hold `/canary-path`, the URL of an unknown route that `tracing.sh` requests, from Spring's route matching | pass |

**Cost.** Every priced row equals input times input rate plus output times output rate, to the pico-USD, and names the newest standard price in effect at `requested_at`. No row had a cached or cache-write count that the simple formula misses.

`ledger.sh` needed no fix.

## Findings

1. **About 0.03 to 0.12 ms is added at p50, and it is not noise** (low). All 8 comparisons were slower than HEAD. The control, HEAD against HEAD, gave -0.07 to +0.01 ms. At p95 the added time was 0.18 to 0.52 ms, against -0.13 to +0.05 ms in the control. An earlier set with 2000 warm-up calls and no control gave -0.09 to +0.22 ms at p50. Section 9 asks for "inside the noise". The cause was not isolated. A single sequential client makes nearly every call its own insert, on the same 4 cores as Postgres, so this load is a bad case for the writer.
2. **A provider's `llmgw` that is not an object passes through unchanged** (informational). `"llmgw":[{"cost_usd":"999.99"}]` and `"llmgw":"999.99"` reach the client on chat replies and on stream chunks. `llmgw.cost_usd` does not exist in either, so it cannot be read as the gateway's cost. On a chunk where the gateway adds its own member, the object replaces the value.
3. **One call during the paused outage took 0.72 s with status 200** (informational). The usual maximum before the outage was 0.07 s. Its position was not recorded. A key lookup that started just before the unpause would explain it; not checked. In the stopped outage the maximum was 0.02 s.

## What this run cannot show

- Real provider behaviour, its billing of a call cut short, and the match with an invoice.
- `buffer_full`, `closed` and `refused` losses: none occurred, so their log lines were not seen here. In both shutdowns with Postgres away, every loss was `shutdown`.
- A SIGKILL during an outage, which loses the whole queue by design. Not run.
- Latency under concurrency, and several gateways writing to one ledger.
- Cache-read, cache-write, tier and long-context prices in a row: no recorded call used them.
- Left out: `tracing.sh` with `COLLECTOR_FAULT=1`, the stopped mock, the OpenAI-only start, `prices.sh` and `auth.sh` with two gateways or a restart, and `live-openai.sh`, which is paid.
