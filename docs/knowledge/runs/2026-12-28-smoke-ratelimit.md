---
id: runs/2026-12-28-smoke-ratelimit
type: run
kind: smoke
title: Team rate limits end to end against compose Redis, Postgres and mock-provider - V4 on an existing database, two gateways, Redis stopped, hung, restarted and cut off by packet loss, charges against the ledger, latency; first real run of ratelimit.sh
status: active
build: eda4b2a + uncommitted RL-01
area_tested: "RL-01 rate limiting, migration V4 on a database with data, one limit over two gateways, SilenceWatch under real packet loss, token charges, SIGTERM, start without Redis; tools/smoke/ratelimit.sh first real run; regression of tracing.sh, chat-completions.sh, streaming.sh, anthropic.sh, embeddings.sh, ledger.sh, auth.sh, prices.sh"
verdict: pass-with-findings
tags: [smoke, rl-01, rate-limit, redis, redis-outage, packet-loss, iptables, migration, shutdown, latency, logging, regression]
related: [systems/rate-limiting, systems/local-stack, bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic, runs/2026-12-28-smoke-ledger]
created: 2026-12-28
updated: 2026-12-29
source_files:
  - tools/smoke/ratelimit.sh
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RateLimitScript.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V4__team_rate_limits.sql
---

**Current verdict: pass-with-findings**, from the [re-run of 2026-12-29](#re-run-2026-12-29) on the fixed build. The first run, below, was a `fail`; its results are kept as they were.

## What was run

- Stack: `deploy/compose.yaml`, 7 services, already up. `gateway-app` (profile `local`) and `mock-provider`, boot jars on JDK 25, one Linux host with 4 cores. No real provider.
- "HEAD" is a gateway built from eda4b2a, exported outside the repository.
- Outages: 8 keep-alive clients, 40 chats/s in all, one team with both limits set too high to refuse. A call "has no limits" when it has no `x-ratelimit-*` header. The gateway was restarted before each outage.
- Packet loss: an iptables chain of its own dropped both directions between gateway and Redis for 30 s. Once on loopback port 6390, where the gateway's peer is `docker-proxy`, and once with the gateway connected straight to the container's address. The gateway's socket was read from `/proc/net/tcp` about every 30 ms.
- Charges were read from `redis-cli MONITOR`, as the tokens each script call added, and compared with ledger rows by team.
- Latency: one keep-alive connection, blocks of 200 calls in random order, 5000 calls per arm and round, 4 rounds with new processes. "None" and "limited" are two teams on one gateway.

## Results

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `stack-check.sh`, before and after | 12 PASS | 12 PASS, twice | pass |
| V4 on the existing database | applied once, data kept | applied in 13 ms, one history row at the end; the 120 teams, 136 keys, 99 prices and 101,457 ledger rows from before are unchanged | pass |
| A team created on HEAD at V3, called after V4 | 200, no limit header | 200, none | pass |
| `ratelimit.sh`, `GATEWAY2` and `GATEWAY_LOG` | all pass | 42 PASS, 0 FAIL, as delivered | pass |
| Same with `REDIS_FAULT=1` | all pass | 52 PASS, 0 FAIL, as delivered | pass, but see finding 1 |
| `REDIS_FAULT=1` after the script change below, one gateway | all pass | 50 PASS, 1 FAIL: `12 no ERROR` got 11 | **fail**, finding 1 |
| 300 calls at once over two gateways, limit 60, five times | 60 or 61 answered | 60 each time | pass |
| Redis stopped for 20 s | served, no wait | 1808 of 1808 are 200; p50 no higher than before; limits back 0.15 s after `start` returned | pass |
| Redis restarted | first call after the reconnect is checked | 13 calls without limits; back 0.05 s after `restart` returned | pass |
| Redis paused for 25 s | at most 100 ms more per call, for about 5 s | p50 104 to 105 ms against 6.2 ms, max 113 ms; usual time again from 5.1 s; limits back 0.02 s after the unpause | pass |
| Packets dropped, loopback | as a hang | 2408 of 2408 are 200; old connection closed at 5.14 s; new attempts time out every 2 s; limits back 0.98 s after the rules went | pass |
| Packets dropped, container address | same | closed at 5.17 s; limits back 1.03 s after the rules went; max 118.5 ms | pass |
| Redis logs per outage | one WARN a minute, one INFO, no line per call | one WARN and one INFO per outage; 3 WARN in 130 s of 2604 unchecked calls. **After a hang, one ERROR per waiting command** | **fail**, finding 1 |
| Charges, 9 kinds of call | equal to the ledger | equal for each kind, below | pass |
| 200 calls, then SIGTERM, three times | all charged | 4600 of 4600 tokens each time; exit in 3.9 to 4.1 s | pass |
| 20 open streams at SIGTERM | all charged | all ended in `[DONE]`; 940 of 940 tokens | pass |
| 200 calls, then SIGTERM, Redis paused | bounded exit, losses logged | exit in 4.5 s; the loss is not in the log | finding 3 |
| Start with Redis stopped | starts, serves, limits follow | up in 4.7 s; 200s; limits 0.56 s after `start` returned; one WARN, one INFO | pass |
| Start with Redis paused | same | up in 6.7 s; limits 0.08 s after the unpause | pass, finding 2 |
| Added p50, a team with limits | below 1 ms | +0.41 to +0.49 ms (p95 +0.57 to +0.65); 8 clients: +0.87 ms (p95 +1.07) | pass |
| Added p50, a team without, against HEAD | inside the noise | -0.04 to +0.01 ms; HEAD against HEAD +0.01 and +0.02 ms | pass |
| `rate_limit` span in Jaeger | outcome and kind | `allowed`, and `refused` with `requests` and `rate_limit_exceeded`; 0.7 to 0.8 ms | pass |
| Regression, web log at TRACE | 0 FAIL | tracing 38, chat 104, streaming 64, anthropic 227, embeddings 240 PASS | pass |
| Regression, `PG_FAULT=1` | 0 FAIL | ledger 52, auth 40, prices 45 PASS | pass |
| Regression, `HANG=1`, without `GATEWAY_LOG` | 0 FAIL | chat 102, streaming 64, anthropic 229, embeddings 241 PASS | pass |
| Team keys, admin key, HMAC secret, provider key, Redis user and password in the gateway logs | 0 | 0, with a right and a wrong Redis password | pass |
| Redis address in the gateway logs | 0 | 3 lines | **fail**, finding 2 |

**Charges.**

| Calls | Ledger tokens | Charged |
|---|---|---|
| 200 chats, OpenAI adapter | 5000 | 5000 |
| 100 streams | 2500 | 2500 |
| 100 embeddings | 500 | 500 |
| 50 chats, Anthropic adapter, cached input included | 2950 | 2950 |
| 50 streams, same | 2950 | 2950 |
| 30 and 20 streams the client left, by adapter | 420 and 300, estimated | 420 and 300 |
| 20 streams the provider cut | 400, estimated | 400 |
| 10 chats the client left | unknown usage | 0, as documented |
| 10 provider 429s | no row | 0 |

**Script changes.** `ratelimit.sh` ran as delivered. Two gaps were closed: scenario 12 hung Redis for about 1 s, so it never reached the 5 s after which the connection is dropped, and now does; scenario 13 looked for `127.0.0.1:6390`, and now for `:6390`, because the driver writes the address in another form.

## Findings

1. **When a hung connection is dropped, every command still waiting logs an ERROR with a stack trace** (high). It breaks the acceptance criterion that a hung Redis writes no line per call. The line is `reactor.core.publisher.Operators: Operator called default onErrorDropped`, with `CompletionException: RedisException: Connection disconnected`. At 40 calls/s: 253 lines and 1.3 MB for one outage, after a pause and after packet loss alike. At 400 calls/s: 2092 lines and 10.6 MB in 0.4 s, written on the one thread that serves Redis. The queue holds 10,000 commands, so about 50 MB is possible (extrapolated). A stopped or restarted Redis gave none. Probable cause, from the stack and the code: `RateLimitScript.run` calls `Mono.fromFuture(..., true)` so that a deadline does not cancel the command, and Reactor reports the later failure of that command as dropped.
2. **A start with Redis hung logs the Redis address** (medium). Same logger, one ERROR with a stack about every 3 s until Redis answers: `RedisConnectionException: Unable to connect to 127.0.0.1/<unresolved>:6390`. It breaks contract 11 of [rate-limiting](../systems/rate-limiting.md): an error's text is never logged. `RedisConnection.open` uses the same call. User and password were not in it.
3. **Charges lost at a shutdown with Redis hung are not reported** (low). The only WARN came at the first failure with `chargesLost=0`; the next is due a minute later, and the process ends before. No `Token charges lost` line either. 200 calls were in the ledger. Whether Redis applied some of the commands after the unpause was not checked.
4. **After packet loss Redis keeps the dead client for a while** (informational). `CLIENT LIST` still showed the old connection 5 s after the rules went, beside the new one. The kernel was still resending its FIN.
5. **Token overshoot** (informational, RL-02's baseline). 30 of 30 concurrent calls were answered: 4200 tokens on a limit of 100 a minute.

## What this run cannot show

- Real provider behaviour, and a Redis on another host: here a round trip is about 0.3 ms.
- The longest recovery after packet loss. An attempt lasts up to 2 s and the pause between attempts up to 1 s, so about 3 s is possible; 1 s was seen, twice.
- The socket during the 25 s pause: the reader failed there, so the 5.1 s comes from call times.
- Packet loss on an idle connection, loss in one direction, and partial loss.
- Failover, Cluster, TLS to Redis, Redis out of memory, an evicted bucket, and more than two gateways.
- Left out: `tracing.sh` with `COLLECTOR_FAULT=1`, since only Redis and Postgres could be stopped, and `live-openai.sh`, which is paid.

## Re-run 2026-12-29

Same setup, on the working tree with the three findings fixed. `ratelimit.sh` is the changed script of the first run. Load for the outages: 8 clients at 40 calls/s or 60 at 400 calls/s, Redis away for 8.5 s.

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `ratelimit.sh`, two gateways | all pass | 42 PASS, 0 FAIL | pass |
| Same with `REDIS_FAULT=1` | scenario 12 passes | 54 PASS, 0 FAIL, `12 no ERROR` included | pass |
| Paused, 40 calls/s, lines the outage added | a handful, no ERROR | 2 lines, 591 bytes (first run: 253 ERROR lines, 1.3 MB) | pass |
| Paused, 400 calls/s | same | 2 lines, 385 bytes (first run: 2092 ERROR lines, 10.6 MB) | pass |
| Packets dropped, 40 and 400 calls/s | same | 2 lines each, 487 and 489 bytes | pass |
| Those lines by logger | | `RedisRateLimiter` only: 1 WARN, 1 INFO per outage | pass |
| Calls in those four outages | all served | 12,456 of 12,456 are 200; about 100 ms more for 5 s, then the usual time | pass |
| Connection given up under packet loss | about 5 s | 5.11 and 5.13 s after the first unchecked call; limits back 0.96 to 0.97 s after the rules went | pass |
| Start with Redis paused, for 30 s | no ERROR, no address, limits follow | one WARN, one INFO; no address; limits 0.83 s after the unpause | pass |
| Start with packets to Redis dropped | same | one WARN, one INFO; no address; limits 0.83 s after the rules went | pass |
| 100 calls, then SIGTERM, Redis paused | the charges are reported | `Token charges lost or unconfirmed: reason=failed lost=100 sinceStart=100`; exit in 4.4 s | pass |
| 160 calls over a longer hang, then SIGTERM | same | `lost=160 sinceStart=160`; exit in 4.2 s | pass |
| Stop with no outage before | no line | none | pass |
| Clean stop after a recovered outage | recorded | the line appears, see finding 6 | finding 6 |
| Added p50, a team with limits | below 1 ms | +0.45 and +0.42 ms (p95 +0.87 and +0.64); two teams without limits differ by 0.00 ms | pass |
| Regression, default modes, no `GATEWAY_LOG` | 0 FAIL | chat 100, streaming 60, ledger 44 PASS | pass |
| Keys, secrets, Redis address in all gateway logs of the re-run | 0 | 0 | pass |

The iptables rules were compared with a copy from before: identical. The only ERROR lines of the re-run, 15, are the upstream faults that the chat and streaming scripts provoke.

**Findings of the first run:** 1, 2 and 3 are fixed. 4 and 5 stand as information.

6. **The stop line after a recovered outage can mislead** (low). It counts every charge whose answer did not come in time, and Redis often applies those later. `redis-cli MONITOR` showed what was applied:

   | Case | Line at the stop | Applied by Redis | Really lost |
   |---|---|---|---|
   | 2 s pause, recovered, 100 good calls, stop | `lost=50` | 160 of 160 calls | 0 |
   | 7 s pause, recovered, 100 good calls, stop | `lost=60` | 150 of 160 | 10 |
   | SIGTERM while paused | `lost=100` | 150 of 150, after the unpause | 0 |
   | Long hang, then SIGTERM while paused | `lost=160` | 100 of 210 | 110 |

   "or unconfirmed" makes the text true, but the field is named `lost`, and the line has no time or cause, so a clean stop looks like the moment of the loss. Its number also differs from the `chargesLost` of the recovery line (6 against 50, 11 against 60), because that one counts charges and this one calls. [rate-limiting](../systems/rate-limiting.md) explains both; the log does not.

**What the re-run cannot show:** a comparison with HEAD, not repeated; the latency samples are 1000 per team and round, so p99 is not given. The regressions left out (tracing, anthropic, embeddings, auth, prices) passed on the earlier build only.

After this re-run the stop line for failed charges was reworded to `Token charges not confirmed by Redis since the start: calls={}`; `BufferedTokenChargesTest` covers it, no smoke run has.
