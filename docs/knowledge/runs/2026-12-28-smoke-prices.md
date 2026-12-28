---
id: runs/2026-12-28-smoke-prices
type: run
kind: smoke
title: Price catalog admin API end to end against compose Postgres and mock-provider - V2 on an existing database, refusals, restart, outages, two gateways, load by table size; first real run of prices.sh
status: active
build: cac9565 + uncommitted COST-01
area_tested: "COST-01 admin price routes, migration V2 on a database with data, snapshot refresh, startup and runtime Postgres outages, two replicas; tools/smoke/prices.sh first real run; regression of chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, auth.sh, tracing.sh"
verdict: pass-with-findings
tags: [smoke, cost-01, prices, migration, postgres-outage, two-gateways, refresh, latency, canary, regression]
related: [systems/local-stack, systems/mock-provider, systems/auth-and-teams, runs/2026-12-28-smoke-tracing, runs/2026-11-04-smoke-teams-and-keys]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - tools/smoke/prices.sh
  - tools/smoke/seed-prices.sh
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceCatalogRefresher.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/PostgresPriceStore.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/postgres/StoreGuard.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V2__model_prices.sql
---

## What was run

- Stack: `deploy/compose.yaml`, 7 services, already up. `gateway-app` (profile `local`) and `mock-provider`, boot jars on JDK 25, one Linux host. No real provider.
- "HEAD" is a gateway built from commit cac9565, which knows only V1. It made a key before V2 was applied, and is the reference for bodies and latency.
- A disposable Postgres container (same image, port 5442, data on tmpfs) served the HEAD comparison and the bulk load. Bulk rows went in by SQL there only; every price in the dev database came through the API.
- "First load fails": Flyway reaches Postgres, while R2DBC points at a closed port that a TCP proxy opens later.
- Latency: both builds up together, one keep-alive connection each, 2000 warm-up calls, then 8 alternating blocks of 200 sequential chats per build. Four rounds, each with new processes, in both start orders.

## Results

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `stack-check.sh`, before and after | 12 PASS | 12 PASS, twice | pass |
| V2 on the existing database | applied once, data kept | version 2 applied in 20 ms; 42 teams and 46 keys have the same MD5 before V2 and at the end of the run; a key made by HEAD answers 200 after V2 | pass |
| `prices.sh`, scenarios 1 to 6 | all pass | 34 PASS, 0 FAIL, 4 SKIP | pass |
| `prices.sh`, `PG_FAULT=1`, adds scenario 7 | all pass | 45 PASS, 0 FAIL, 3 SKIP | pass |
| 503 with Postgres paused, 10 GET and 10 POST | at most 1.5 s, nothing stored | 0.52 to 1.01 s; no row from any refused POST | pass |
| Regression, default timeouts | 0 FAIL | chat 104, streaming 64, anthropic 227, embeddings 238, auth 34, tracing 38 PASS; 0 FAIL | pass |
| Regression, `HANG=1`, web log at TRACE | 0 FAIL | chat 106, streaming 68, anthropic 229, embeddings 243 PASS; 0 FAIL | pass |
| `auth.sh`, `PG_FAULT=1` | 0 FAIL | 40 PASS | pass |
| Reply bodies against HEAD, IDs and `created` masked | equal | 24 of 24 pairs equal: both adapters; non-stream, stream, stream with usage; default, cached, cache-write and omitted usage | pass |
| Scenario 9: restart | same rows, right `in_effect` on the first GET | 17 rows equal, except a price scheduled to start while the gateway was down: false before, true on the first GET | pass |
| U4: 8 shutdowns with a 20 ms refresh interval | no failed refresh logged | 0 WARN, 0 ERROR | pass |
| Start with Postgres stopped | Flyway fails the start | exit code 1 after 4.6 s, "Connection to 127.0.0.1:5440 refused" | pass |
| Start, first load fails after Flyway | the start goes on, WARN, `in_effect` null until a load | up after 24.2 s, one refresher WARN; GET 503 while down; then 17 rows `null`, then 11 true and 6 false after the next refresh, with one INFO | pass, finding 2 |
| Scenario 10: two gateways, 3 s interval, n=30 at random offsets | at most 3 s | first read false in 30 of 30; lag min 0.13, median 1.20, max 3.02 s | pass, see below |
| Refresher log over a 40 s outage | one WARN, one INFO | one of each; the store guard adds one WARN per failed operation, as specified | pass |
| `service_tier` `unrecognised` (both providers), `default` (openai) | 400, param `service_tier`, value not echoed | as expected; same for a tier outside the pattern | pass |
| `effective_from` in 2020, and 1 s ago | 400, param `effective_from` | as expected | pass |
| Rows after 11 refused bodies | unchanged | 14 before, 14 after | pass |
| Added p50 against HEAD, `mock-chat` | none | -0.04 to +0.02 ms over 4 rounds | inside the noise |
| Added p50 against HEAD, `mock-claude` | none | +0.22 ms in the first round, -0.04 to +0.02 ms in the next 3 | inside the noise |
| Secrets in 18,279 log lines, two gateways at web TRACE | 0 | 0 for the admin key, HMAC secret, provider key, any `llmgw_` key, any `Bearer` value | pass |

**Lag.** The maximum, 3.016 s, includes a poll step of 20 ms plus one GET. The loop waits the interval after each load ends, so the true bound is the interval plus one load.

**Load by table size (U5).** `POST` time covers the insert and the full reload that follows it; 21 calls per size.

| Rows | p50 | max | `in_effect` in the reply |
|---|---|---|---|
| 5 | 12.8 ms | 17.0 ms | true |
| 326 | 17.4 ms | 36.6 ms | true |
| 3,052 | 36.0 ms | 72.6 ms | true |
| 10,078 | 77.4 ms | 109.5 ms | true |
| 50,104 | 362 ms | 714 ms | true |
| 200,130 | 1,051 ms | 2,004 ms | false in 21 of 21, see finding 1 |

The claim holds: hundreds of rows cost a few milliseconds. With about 3,100 rows the gateway starts in 4.3 s with no warning.

`prices.sh` and `seed-prices.sh` needed no fix.

## Findings

1. **Past some table size the catalog stops loading, and only a WARN says so** (low: far above the expected size). A full load shares the 1 s `store-timeout` of single-row operations. At 200,130 rows every load hit it: `Price store unavailable: cause=deadline`. A new price got 201 with `in_effect: false` and never came into use on that replica. A restart came up after the 10 s `startup-timeout` with no catalog. The limit is between 50,000 and 200,000 rows on this host, lower on a slower link. Raising `llmgw.prices.store-timeout` (at most 10 s) should move it; not tried. In the same two processes Netty logged `LEAK: DataRow.release() was not called` and `LEAK: ByteBuf.release() was not called`, 5 reports against 44 deadlines. The cause was not traced; the timing points at a result cut by the deadline. At 456 rows, with each result stalled partway and leak detection at `paranoid`, 69 deadlines gave 0 reports.
2. **With R2DBC down at startup, two waits add up and log about 190 WARN lines** (low). The price load and the team warm-up each retry for 10 s, one after the other, every 100 ms, and the store guard logs each attempt: 97 lines from each store. The port opens after 24 s instead of about 4 s. A readiness probe with a shorter limit would restart the pod.

## What this run cannot show

- A price applied to a call: no request path calls `CostCalculator` yet (COST-02), so `in_effect` stands in for it. That the last snapshot keeps pricing during an outage rests on the unit tests, because GET answers 503 then.
- The tier, audio and cache-write split read from a provider: nothing over HTTP exposes `Usage.billing`, and the mock was not made to send a `cache_creation` split, a non-default tier or audio tokens.
- Real provider behaviour (U6 to U9), and latency under concurrency: calls were sequential.
- A partition that cuts off one replica only.
- Left out: `tracing.sh` with `COLLECTOR_FAULT=1`, the stopped mock, the OpenAI-only start, and `live-openai.sh`, which is paid.
