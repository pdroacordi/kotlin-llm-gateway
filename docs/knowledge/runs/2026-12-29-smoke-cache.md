---
id: runs/2026-12-29-smoke-cache
type: run
kind: smoke
title: Exact response cache end to end against compose Redis, Postgres and mock-provider - V5 on a database with data, two gateways, Redis stopped, hung and cut off by packet loss with limits on, latency of off, miss and hit; first real run of cache.sh
status: active
build: 46e6852 + uncommitted CACHE-01
area_tested: "CACHE-01 exact response cache on both adapters, migration V5, two gateways, ledger and spans of a hit, Redis outages with cache and limits both on, latency; tools/smoke/cache.sh first real run; regression of ratelimit.sh, tracing.sh, chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, ledger.sh, auth.sh, prices.sh"
verdict: pass-with-findings
tags: [smoke, cache-01, cache, redis, redis-outage, packet-loss, iptables, migration, latency, logging, privacy, regression]
related: [systems/caching, systems/rate-limiting, systems/local-stack, gotchas/mono-from-future-logs-a-failure-after-the-deadline, runs/2026-12-28-smoke-ratelimit]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - tools/smoke/cache.sh
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisResponseCache.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/SilenceWatch.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V5__team_response_cache.sql
---

## What was run

- Stack: `deploy/compose.yaml`, 7 services, already up. Redis was recreated for its new command. `gateway-app` (profile `local`) and `mock-provider` with no added latency, boot jars on JDK 25, one Linux host with 4 cores. No real provider.
- Heap: 768 MB for the gateway, except in the embeddings re-run and the runs after it, which used the JVM's default.
- Outages: keep-alive clients at 40 calls/s (8 clients) or 400 (60), one team with the cache on and limits too high to refuse. Half the calls repeat five prompts, half are new. A new gateway for each outage. Packets were dropped by iptables in both directions, on loopback port 6390, or on the container's address with the gateway connected straight to it.
- Latency: keep-alive connections, one team per arm on one gateway, blocks in random order, 3 rounds with new processes. Per arm and round: 1200 sequential calls, and 1800 from 8 processes with 5 ms between calls. The client's time is included.
- "HEAD" is a gateway built from 46e6852, exported outside the repository. It was compared in 2 separate rounds with equal warm-up; an arm for it in the 3 rounds had a quarter of the warm-up and was discarded.

## Results

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `stack-check.sh`, before and after | 12 PASS | 12 PASS, twice | pass |
| V5 on the existing database | applied once, data kept | applied in 9 ms; counts of teams, keys, prices and ledger rows, and a hash of team IDs and names, unchanged; every existing team is off | pass |
| `cache.sh` as delivered, two gateways, log | all pass | 68 PASS, 2 FAIL, both one script error | finding 1 |
| Same, script corrected, 46 s after that run's WARN | all pass | 68 PASS, 1 FAIL: `13 one WARN` got 0 | finding 2 |
| Same with `REDIS_FAULT=1`, twice, once on new gateways with the web log at TRACE | all pass | 79 PASS, 0 FAIL, twice | pass |
| Anthropic and OpenAI routes, one request repeated | `hit`, same body, no call | `miss` then `hit`, equal body hashes, 1 then 0 calls at the mock, cost 0 | pass |
| Two teams, same request | not shared | the second team's first call is a `miss` with 1 provider call and another body, on both routes | pass |
| Ledger, 4 misses and 6 hits by request ID | rows for misses only | 1 row for each miss, 0 for each hit | pass |
| Spans in Jaeger, the same 10 calls | a hit has no `chat` | each hit: `auth`, `cache_lookup` with `hit` and its age, and no `chat`; each miss has `chat` | pass |
| Limit of 3 requests a minute: a miss, then repeats | a hit uses a request, no tokens | `miss`, `hit`, `hit`, then 429; tokens left fell once, after the miss | pass |
| Prompt and reply markers | in no key name, log or span | 0 in 107 key names, 0 in both gateway logs (one at web TRACE), 0 in the Jaeger reply for the 10 calls; the prompt in 0 of 107 entries | pass |
| Redis paused or stopped, packets dropped, cache and limits on | all 200 | 44,989 of 44,989 calls are 200 in 8 outages | pass |
| Added time per call in those | at most 150 ms, for about 5 s | table below | pass |
| Paused, cache on, no limits | at most 50 ms more | p50 55 ms against 5.1 ms, for 5.0 s | pass |
| Log added per outage | no line per call, no ERROR | 4 lines, 1096 to 1204 bytes, at 40 and at 400 calls/s: one WARN and one INFO each from the limiter and the cache | pass |
| Start with Redis paused | starts, serves, recovers | up in 7.8 s; `miss` in 0.10 s; `hit` 0.12 s after the unpause; no ERROR, no address | pass |
| `DELETE .../cache/entries` with Redis paused | 503 within 30 s | 503 `response_cache_unavailable` after 30.01 s; after recovery, 200 `{"deleted":333}` | pass, finding 4 |
| p50 of a hit | below 5 ms | 0.57 to 0.64 ms | pass |
| p50 added by a miss | below 1 ms | +0.36 to +0.44 ms; 8 clients +0.54 to +0.65 ms | pass |
| p50 added with the cache off, against HEAD | inside the noise | +0.05 and +0.07 ms; 8 clients +0.11 and -0.05 ms; two equal teams differ by up to 0.06, and by up to 0.15 ms with 8 clients | pass |
| Regression: `ratelimit.sh`, two gateways, then with `REDIS_FAULT=1` | 0 FAIL | 42 and 54 PASS | pass |
| Regression, web log at TRACE | 0 FAIL | tracing 38, chat 104, streaming 64, anthropic 227 PASS; embeddings 234 PASS, 6 FAIL from this run's 768 MB heap, then 240 PASS on the default heap | pass |
| Regression, `PG_FAULT=1` | 0 FAIL | prices 45, auth 40, ledger 52 PASS | pass |
| Regression, `HANG=1`, without `GATEWAY_LOG` | 0 FAIL | chat 102, streaming 64, anthropic 229, embeddings 241 PASS | pass |

**Outages, cache and limits on.** Times from the fault, or from the start of the restore command. "Back" is the first call with limit headers and the first `hit`.

| Fault | Calls/s | p50 before | p50, first 5 s | Longest | Usual time again | Back: limits / hit |
|---|---|---|---|---|---|---|
| Paused 25 s | 40 | 4.2 ms | 153 to 155 ms | 158.8 ms | 5.1 s | 0.05 / 0.07 s |
| Paused 8.5 s | 400 | 2.1 ms | 152 to 153 ms | 179.5 ms | 5.2 s | 0.03 / 0.03 s |
| Dropped on loopback, 20 s | 40 | 4.7 ms | 153 to 155 ms | 167.1 ms | 5.1 s | 1.02 / 0.04 s |
| Dropped on loopback, 8.5 s | 400 | 2.2 ms | 152 to 153 ms | 179.3 ms | 5.1 s | 0.88 / 0.90 s |
| Dropped to the container, 12 s | 40 | 4.5 ms | 154 to 155 ms | 162.0 ms | 5.1 s | 0.54 / 0.64 s |
| Dropped to the container, 8.5 s | 400 | 2.1 ms | 152 ms | 174.1 ms | 5.2 s | 0.93 / 1.01 s |
| Stopped 10 s | 40 | 5.0 ms | 3.7 to 4.8 ms | 15.4 ms | no wait | 0.51 / 0.71 s |
| Stopped 8.5 s | 400 | 2.2 ms | 1.3 to 1.6 ms | 15.3 ms | no wait | 0.85 / 0.85 s |

150 ms is the sum of the limiter's 100 ms and the lookup's 50 ms. The rest of the longest times is the usual call and its spread.

**Latency, ms, p50 / p95,** the range over 3 rounds:

| Arm | Sequential | 8 clients |
|---|---|---|
| Cache off | 0.96 to 1.01 / 1.59 to 1.91 | 0.96 to 1.01 / 2.04 to 2.46 |
| Miss | 1.33 to 1.45 / 2.44 to 2.69 | 1.50 to 1.66 / 3.60 to 4.80 |
| Hit | 0.57 to 0.64 / 0.88 to 1.02 | 0.77 to 0.85 / 1.37 to 1.61 |
| Miss less off, by round | +0.36 to +0.44 / +0.53 to +1.10 | +0.54 to +0.65 / +1.15 to +2.34 |

`cache.sh` gives higher figures (2.6 to 6.3 ms off, 1.4 to 2.3 ms a hit), because it opens a connection for each call.

**Script changes.** No assertion was touched: `reset_mock` before scenario 10 (finding 1), and a header line on the minute between two runs (finding 2).

## Findings

No defect in the gateway was found.

1. **`cache.sh` scenario 10 inherited the mock's answer from scenario 8** (script, fixed). The fixed one-word answer `later` is not cut by `max_tokens: 1`, so it ended in `stop` and was rightly stored: `10 it was cut` got 0, and the team had 2 entries where 1 was expected. By hand, after a reset the same request ends in `length`.
2. **Two runs of `cache.sh` within a minute on one gateway fail `13 one WARN`** (script, documented in its header). The WARN comes at most once a minute, by design. The first run's was at 03:29:20, the second run's scenario fell inside that minute, and the next WARN, at 03:30:46, said `count=2`, so the entry was counted.
3. **`cache.sh` scenario 17 does not reach the drop of a hung connection** (low, script, not changed). Its hang lasts for 10 calls, under 1 s, and the connection is given up after 5 s, which is where RL-01's log flood was. Its `no ERROR` therefore does not cover that case; the hand runs above do. `ratelimit.sh` had the same gap, closed on 2026-12-28.
4. **A delete against a hung Redis with no other traffic waits the full 30 s** (informational, inside the contract). `SilenceWatch` gives a connection up only at a second timeout, at least 5 s after the first. A lone `SCAN` times out once, at 30 s.

## What this run cannot show

- Real provider behaviour, and Redis on another host: a round trip here is well under 1 ms.
- Eviction and a full Redis: 384 MB was never filled. The memory of a full write queue was not measured.
- Whether the outage calls that were not confirmed were stored; the counters are not exported until OBS-02.
- p99 as a target: the samples are small, and client and gateway share 4 cores.
- Packet loss in one direction, partial loss, failover, Cluster, TLS to Redis, more than two gateways.
- Text in logs with the Redis driver at DEBUG; only the web log was raised.
- An outage with two gateways under load: the second was stopped for the outage runs.
- Left out: `tracing.sh` with `COLLECTOR_FAULT=1`, the scenarios the older scripts mark as manual, and `live-openai.sh`, which is paid.

**Left in the dev stack:** the database at V5; 126 teams, 134 keys, 11 prices and 153,621 ledger rows more than before (now 381, 416, 125 and 642,008), none deletable; 70 teams with a cache lifetime. Cache entries expire within an hour. Redis was emptied by its recreation and by each stop. The iptables rules equal the copy from before, and the apps are stopped.
