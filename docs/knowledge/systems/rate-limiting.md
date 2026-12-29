---
id: systems/rate-limiting
type: system
title: Rate limiting: requests and tokens per minute per team, one draining bucket per limit in Redis, one Lua script per decision, fails open
status: active
tags: [rate-limit, redis, lua, lettuce, teams, tokens, headers, fail-open]
related: [patterns/one-lua-script-per-decision, patterns/catalog-snapshot-for-a-non-suspending-read, patterns/port-fake-proved-by-a-shared-contract-test, patterns/one-error-funnel, systems/auth-and-teams, systems/caching, systems/cost, systems/observability, systems/request-context-and-errors, systems/local-stack, bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic, bugs/rate-limit-refusal-leaves-a-bucket-that-no-longer-fits, bugs/gateway-with-old-settings-erases-token-debt, bugs/rl-01-tests-pass-without-the-behaviour-they-name, bugs/reporting-span-exporter-logs-every-flap-of-the-collector, bugs/team-store-timeout-resumes-on-default-executor, gotchas/tcp-keepalive-does-not-run-while-data-is-unacknowledged, gotchas/mono-from-future-logs-a-failure-after-the-deadline, gotchas/blockhound-does-not-watch-dispatchers-default]
created: 2026-12-28
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/Admission.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/RateLimiterPort.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/TeamLimits.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/TeamRateLimiter.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/team/TeamSettingsBook.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cost/UsageSinks.kt
  - gateway-core/src/testFixtures/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/InMemoryRateLimiter.kt
  - gateway-infra/src/main/resources/redis/rate_limit.lua
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/SilenceWatch.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RateLimitScript.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/Outcome.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisRateLimiter.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/FailureCause.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/OutageLog.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ratelimit/BufferedTokenCharges.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/ratelimit/TokenChargeStats.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V4__team_rate_limits.sql
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/ratelimit/RateLimitWebFilter.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/ratelimit/RateLimitHeaders.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/RateLimitConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/RateLimitProperties.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/RedisProperties.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/RedisWarmup.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/TeamSettingsConfiguration.kt
  - tools/smoke/ratelimit.sh
---

## Summary

An operator gives a team a number of requests and of tokens per minute with `PUT /admin/v1/teams/{teamId}/limits`. Every replica enforces them from one bucket per team in Redis. A team over a limit gets 429 `rate_limit_exceeded` with `retry-after`, before the gateway reads the body. A call's tokens are known only at its end and are charged then, so the token limit refuses the calls after an overrun, not the ones that cause it. With Redis away, calls go on unlimited. Built: RL-01. Reservation before the call is RL-02, concurrency limits and a breaker are RL-03.

## Contract (never break)

1. One atomic Redis script per decision, never a read and then a write from the JVM. `RedisRateLimiterConcurrencyTest` "callers that ask together get no more than the limit".
2. A limit belongs to a team, never to a key: all keys of a team share its bucket, and two teams share nothing. `RateLimitRouteTest` "two keys of a team share a bucket, and another team has its own".
3. A limit is one limit over all replicas. `RateLimitAcrossGatewaysTest`.
4. The limiter fails open. With no answer within `llmgw.rate-limit.timeout` the call goes on, with no `x-ratelimit-*` header. The start does not need Redis. `RedisRateLimiterFailureIntegrationTest`, `RedisOutageIntegrationTest`, `RateLimitRouteTest` "with no answer from the limiter the call goes on with no limit header".
5. Absent limit headers mean "not known", never "no limit". `RateLimitHeadersTest`.
6. Every authenticated `/v1` request counts one request, whatever its result, and a refusal counts none. A refused call has no body read, no provider call and no ledger row. `RateLimitRouteTest` "chat, stream, embeddings and an unknown path count, and a 429 does not", "a refused team's body is not read".
7. The tokens charged are those of the call's ledger row. Unknown usage is charged nothing, and so is a hit of the response cache, which has no row and counts one request. `TokenChargeRouteTest`, `CacheRouteTest` "a hit uses one request and no tokens, and leaves no ledger row".
8. A charge is sent at most once and never delays, fails or changes a reply. Only a script that did not run (`NOSCRIPT`) is sent again. `RedisRateLimiterFailureIntegrationTest` "a charge whose connection is cut before the reply is applied once and never sent again", `BufferedTokenChargesTest`, `TokenChargeRouteTest` "a limiter that stops answering changes no reply but the limit headers".
9. A refusal takes nothing from either limit, and a caller leaves a limit it does not name as it is. `RateLimiterContract` "a refusal for tokens takes no request", "a limit a call does not name keeps its use, which drains until it is named again".
10. A team with no limit costs no Redis call and has no limit header and no `rate_limit` span. `RateLimitRouteTest` "a team with no limit asks the limiter nothing and gets no limit header", `TraceTreeTest`.
11. A key, the Redis URI, a password and an error's text are never logged: a failure is logged by its class. `RedisRateLimiterFailureIntegrationTest` "an error of the script lets calls through with one ERROR that holds no text of Redis", "attempts to open a connection to a server that never answers log no address", `StartupFailureTest`.

## The contract for clients

| Condition | Status | `type` | `code` |
|---|---|---|---|
| No request left | 429 | `requests` | `rate_limit_exceeded` |
| No token left | 429 | `tokens` | `rate_limit_exceeded` |
| The provider's own 429 | 429 | `rate_limit_error` | `upstream_rate_limited` |

- With both limits used up, the row is the one with the longer wait. `retry-after` (s) and `retry-after-ms` say when a call fits, rounded up.
- On every `/v1` reply of a team, three headers for each limit it has: `x-ratelimit-limit-*`, `x-ratelimit-remaining-*`, `x-ratelimit-reset-*`, with `requests` or `tokens`. Streams, 4xx and 429s have them too.
- `remaining-requests` counts this call. `remaining-tokens` is what was left at admission: neither this call nor others in flight are in it, and it is 0 while the team owes tokens.
- `reset` is the time until nothing is in use, not until the next call fits: `17ms`, `6s`, `1m0s`, rounded up. The names and formats are meant to be OpenAI's; its page could not be opened, so they are not verified (RL-01, claim U7).

## How it works

- **Filter** (`RateLimitWebFilter`, order `HIGHEST_PRECEDENCE + 2`, after `AuthWebFilter`). It acts when `TeamContext` is present, so auth's path match is the only one. It asks `TeamRateLimiter.admit` in a `rate_limit` span, writes the headers, then goes on or raises `GatewayError.RateLimited` for the one mapper ([request-context-and-errors](request-context-and-errors.md)). It runs before the body, the model and the route, so a bad body and an unknown path count.
- **Limits** (`TeamLimits`): `requests_per_minute` and `tokens_per_minute` on the team's row, null for the configured default, which is off. They are read from `TeamSettingsBook`, a snapshot loaded at startup, every `refresh-interval` and after a local `PUT` ([pattern](../patterns/catalog-snapshot-for-a-non-suspending-read.md)), because the charge at a stream's end may not suspend.
- **Bucket.** What is in use rises with each call and falls at `limit / 60 s`, continuously. A call is admitted if one request and one token fit under the limits. An idle team has no key.
- **Debt.** A charge can take a bucket past its limit. The excess is carried, so the average holds, up to 5 minutes of the limit: `used` is at most 6 times the limit. Use beyond that is forgiven.
- **Script** (`rate_limit.lua`, [pattern](../patterns/one-lua-script-per-decision.md)). `admit`: one request and one token must fit, one request is added. `charge`: nothing must fit, n tokens are added. A negative number gives back, for RL-02. The clock is Redis's own `TIME`.
- **What a step writes.** An admitted call or a charge writes the use and the time of each limit it names, and the expiry. Each limit has its own time, so a caller that does not name a limit, such as a replica that has not refreshed yet, leaves that bucket and its expiry as they are. A refusal writes nothing, with two exceptions: a use stamped ahead of Redis's clock is stamped again, or the team would be refused until the clock caught up; and a key that would expire before its reset, as after a limit was lowered, gets a longer expiry.
- **Client** (`RedisConnection<String>`, `RateLimitScript`). One Lettuce connection per replica for all the limiter's callers. The response cache has a second `RedisConnection`, with a client and a silence watch of its own, so a large reply never holds back a decision ([caching](caching.md)). The deadline, `Outcome`, `SilenceWatch` and `OutageLog` below are code both share. While it is down a command fails at once instead of waiting in a queue, no command is ever sent again, and at most 10 000 wait for an answer. Each default of Lettuce does the opposite. The deadline is one `Mono.timeout` over `EVALSHA` and, after `NOSCRIPT`, `EVAL`. It does not cancel the command. How a command or a connection attempt ended reaches Reactor as a value (`Outcome`), because Reactor logs a failure that comes after the deadline. The caller then resumes on `Schedulers.parallel()`, not on the one thread that reads Redis.
- **Noticing a dead connection.** `SilenceWatch` closes the connection when a command has timed out and no answer at all, not even a late one, came in the next 5 s; the next timeout after that triggers it, and Lettuce opens a new connection. A Redis that only answers late keeps its connection. This is needed because TCP keep-alive (idle 5 s, every 1 s, 3 times) sends no probe while a command is unacknowledged, so it covers an idle connection only ([gotcha](../gotchas/tcp-keepalive-does-not-run-while-data-is-unacknowledged.md), [bug](../bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic.md)). `SilenceWatchTest`, `RedisRateLimiterFailureIntegrationTest` "under traffic a Redis that vanishes is left for a new connection within seconds".
- **Start** (`RedisWarmup`). The connection is opened and the script run once before the server accepts requests, for at most `connect-timeout`. After a failure it tries every second until one attempt succeeds; from then on Lettuce reconnects by itself, at most 1 s apart.
- **Charging** (`BufferedTokenCharges`). `CallMeter`'s sink is `UsageSinks`: the ledger, then the charges ([cost](cost.md)). `record` skips unknown usage and a team with no token limit, and does a `trySend` to a queue of 10 000. One coroutine on `Dispatchers.Default` takes what waits, adds it up by team and charges each team once.
- **Stop.** `close()` writes the waiting charges for at most 1 s, then logs what was lost or not confirmed. Spring closes it before the Redis connection.

| Redis key | Type | Fields | Expiry |
|---|---|---|---|
| `llmgw:rl:{<team id>}` | hash | `r` and `ra`: requests in use, a decimal, and the µs on Redis's clock when that was written; `t` and `ta`: the same for tokens | when both limits are drained, plus 1 s: at most 6 minutes and 1 s |

The braces are a Cluster hash tag: any key later added for a team shares its slot. One bucket takes 137 bytes by `MEMORY USAGE`.

## Choosing limits

**Set both limits.** The request limit is exact and bounds how many calls can start. The token limit alone bounds use over time and not a burst:

- **Overshoot.** Every call in flight when the bucket fills was already admitted, so the overshoot is the sum of their tokens. On a limit of 10 000 tokens a minute, 50 concurrent calls of 4 000 use 200 000 inside a minute; the team is then refused for 5 minutes. RL-02 closes this.
- **Burst.** After a quiet minute a team can use its whole limit at once, and at most twice the limit in any 60 s. The limit is an average with a burst, not a fixed window.
- **One large call.** A call larger than the whole token limit is admitted if any token is left, and the team then owes the rest.
- **Serial clients.** A charge arrives a moment after the reply, so the next call can still pass.

```bash
curl -sS -X PUT http://127.0.0.1:8080/admin/v1/teams/<team id>/limits \
  -H @<file with the admin Authorization header> -H 'Content-Type: application/json' \
  --data '{"requests_per_minute": 600, "tokens_per_minute": 200000}'
```

- The call replaces both limits, and both members are required. An integer sets one: 1 to 1 000 000 requests, 1 to 1 000 000 000 tokens. `null` means the gateway's default. `600.0`, a missing member and an unknown one are a 400.
- It holds at once on the replica that took it and within `refresh-interval` on the others. Use already in the bucket stays, so a raised limit gives room at once and a lowered one can refuse for up to 6 minutes.
- Where a default is configured there is no "unlimited": set the largest number. To take a team off the air, revoke its keys.
- Limits cap tokens, not spend: budgets are COST-03.

What a team has in use, at the last write:

```bash
docker compose -f deploy/compose.yaml exec -T redis redis-cli HGETALL 'llmgw:rl:{<team id>}'
```

`DEL` on that key forgives everything in use, debt included.

## Failure behaviour

**Fails open.** The limiter protects fairness between teams that are already authenticated, so its outage must not become an outage of every team (ADR-026). Until Redis is back nothing holds a team below the provider's own limit.

| Condition | Client | State |
|---|---|---|
| Redis refuses connections | Served, no limit headers, no wait | Charges are lost and counted |
| Redis hangs | Served, at most `timeout` (100 ms) later per call, no limit headers | As above. A charge that timed out may have been applied. After 5 s with no answer the connection is dropped, and calls then fail at once until a new one is up. RL-03 adds a breaker |
| The Redis host vanishes with no reset | As a hang | As a hang. Limits hold again once a new connection reaches a Redis at the address |
| Redis restarts | The first call after the reconnect is checked | Buckets are empty: each team gets at most one extra burst, and debts are gone |
| Failover to a replica | As a restart of the connection | The last writes can be lost. A new clock that is behind drains nothing for that step; one that is ahead drains too much, once |
| Script cache lost | One more round trip | None |
| Redis out of memory, `noeviction` | Served unchecked, WARN | The write is refused. The response cache can fill Redis, so never run it with this policy |
| A bucket is evicted | None | One extra burst for that team. `deploy/compose.yaml` sets 384 MB and `allkeys-lru`. A bucket in use survives while cached replies turn that memory over slowly: at 3 s a turnover it did, within 1 to 2 s it did not ([sizing](caching.md#sizing-redis)) |
| A bug in the script or the adapter | Served unchecked, ERROR | |
| Postgres down | The last limits hold, with no age limit | `PUT` gives 503 `team_store_unavailable` |
| No settings loaded since the start | Only the configured defaults apply | WARN `Team settings not refreshed` |
| Client leaves during admission | | Its request may be counted |
| Process killed | | Waiting and in-flight charges are lost |

**What a lost charge costs:** a looser limit for that team, until the use would have drained. It is never retried, because after a timeout nobody knows whether it was applied, and a double charge would refuse a team that did nothing.

| Loss (`BufferedTokenCharges.stats()`) | When | Log |
|---|---|---|
| `failed` | Redis did not confirm it | in the limiter's line, `chargesLost`, as charges asked for, each of which can hold many calls; at `close()` a WARN with the calls since the start |
| `buffer_full` | 10 000 charges wait | WARN |
| `closed`, `shutdown` | It came after `close()`, or `close()` gave up on it | WARN |

**Logs.**
- An outage: WARN `Rate limits not enforced: cause={} unchecked={} chargesLost={}`, at most once a minute, and INFO `Rate limits enforced again` on recovery from an outage it warned about. A success does not reset the minute.
- A bug: ERROR `Rate limits not enforced because of a bug: cause={}`, at most once a minute.
- Lost charges, counted in calls: WARN `Token charges lost: reason={} lost={} sinceStart={}`, at most once a minute per reason, with no limit from `close()` on. `close()` writes one for each reason with something not said yet. Failed charges are said only then, as WARN `Token charges not confirmed by Redis since the start: calls={}`: a clean stop after an outage has that line too, and Redis may have applied some or all of them.
- A command or a connection attempt that fails after its deadline: nothing ([gotcha](../gotchas/mono-from-future-logs-a-failure-after-the-deadline.md)).
- `Team limits set: team={} requests={} tokens={}` at INFO, per `PUT`.
- A refusal has only the mapper's DEBUG line, since a client could otherwise write our log at will.
- `io.lettuce.core` is off: its reconnect watchdog warns with the address every 10 s of an outage.

**Counters.** `RedisRateLimiter.stats()`: allowed, refused by kind, unchecked by cause (`UNREACHABLE`, `TIMEOUT`, `REFUSED`, `BUG`), charges failed. `BufferedTokenCharges.stats()`: recorded, charged, waiting, lost by reason. Nothing exports them until OBS-02. The span is in [observability](observability.md).

## Known limits

- **Token overshoot** and the burst, above.
- **A hung Redis costs every limited call 100 ms** until its connection is dropped after 5 s; one that answers late keeps its connection, so there it has no end. The charge writer waits up to 100 ms per team with charges waiting, one team after another (RL-03).
- **A cancelled non-stream call** has unknown usage and is charged nothing (RL-02).
- **A team that overruns by more than 5 minutes of its limit again and again** gets more than its average.
- **A body that has already arrived is parsed on a `parallel` thread**, where the limiter's hop left the request, not on the event loop. BlockHound watches those threads, and Reactor's timers share them (RL-01, claim U6). Accepted.
- **Unauthenticated traffic is not limited**: it has no team ([auth-and-teams](auth-and-teams.md), Accepted risks).
- **No limit per key, model or provider.** No roadmap row asks for one.
- **No Cluster or Sentinel client** (OPS-02, OPS-03). The key layout is ready for Cluster.
- **A JVM `Error` in the charge writer** ends it until a restart: ERROR `Token charging stopped until a restart`, and later charges are lost as `closed`.

## Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.redis.uri` | `redis://${LLMGW_REDIS_HOST:127.0.0.1}:${LLMGW_REDIS_PORT:6390}` | `rediss://` for TLS. A user, a password or a query in it stops the start, because the URI could be printed |
| `llmgw.redis.username`, `llmgw.redis.password` | `${LLMGW_REDIS_USERNAME:}`, `${LLMGW_REDIS_PASSWORD:}` | From the environment only. Blank: the default user, no authentication |
| `llmgw.redis.connect-timeout` | `2s` | One attempt, and what the start may wait for each of the two connections, the limiter's and the cache's, one after the other. Positive, at most 10 s |
| `llmgw.rate-limit.timeout` | `100ms` | One decision or charge, a `NOSCRIPT` retry included. 1 ms to 1 s |
| `llmgw.rate-limit.default-requests-per-minute` | none | For a team whose own value is null. 1 to 1 000 000 |
| `llmgw.rate-limit.default-tokens-per-minute` | none | As above. 1 to 1 000 000 000 |
| `llmgw.team-settings.refresh-interval` | `30s` | The lag of a changed limit or cache lifetime on other replicas. Positive, at most 5 m |
| `llmgw.team-settings.startup-timeout` | `10s` | The first load, attempts included. Positive, at most 2 m |

A value out of bounds stops the start and names the property, never the value (`StartupFailureTest`). Constants: 5 minutes of debt (`rate_limit.lua` and `InMemoryRateLimiter`), 10 000 waiting charges and 1 s to write them at shutdown (`BufferedTokenCharges`). None of these numbers has a public source; they are this project's judgment.

## How to extend

- **RL-02:** a reservation is "n tokens must fit, add n", a settlement "nothing must fit, add actual minus n". Both run today in the script and in `RateLimiterContract`. A refund that may be retried needs a marker key per call in the same slot.
- **A change to the arithmetic** goes into `rate_limit.lua` and `InMemoryRateLimiter` together, starting with a red case in `RateLimiterContract`, which runs on both.
- **Another provider call in a request** (RTE-02) is charged through `CallMeter` with no new code, and counts no second request.
- **Another user of Redis** takes a `RedisConnection` of its own (`ofText`, `ofBytes`), as the cache does, if its answers can be large. Its commands must be safe to lose, since a write is never sent again.
- **Another per-team setting** goes into `TeamSettings` and `loadSettings`, not into a second snapshot, as the cache lifetime did.

## Tests

- `gateway-core`: `TeamLimitsTest`, `TeamRateLimiterTest`, `TeamSettingsBookTest`, `UsageSinksTest`, `ErrorReplyTest`, `InMemoryRateLimiterTest`, which runs `RateLimiterContract` on the fake.
- `gateway-infra`, no Docker: `BufferedTokenChargesTest` on virtual time, `OutageLogTest`, `OutcomeTest`, `SilenceWatchTest`, `SpanMappingTest`.
- `gateway-infra`, `integrationTest`: `RedisRateLimiterIntegrationTest` (the same contract on the script, expiry, `SCRIPT FLUSH`), `RedisRateLimiterConcurrencyTest` (two connections), `RedisRateLimiterFailureIntegrationTest` (paused, stopped, restarted, out of memory, a connection cut, silent or late behind `CuttingProxy`, and what every logger writes when a dead connection is dropped), `RedisBlockHoundIntegrationTest`, `V4MigrationIntegrationTest`.
- `gateway-app`, no Docker: `RateLimitRouteTest`, `RateLimitHeadersTest`, `TokenChargeRouteTest`, `AdminLimitsRouteTest`, `SnapshotRefresherTest`, `RedisWarmupTest`, `StartupFailureTest`, `BlockHoundIntegrationTest`, `TraceTreeTest`.
- `gateway-app`, `integrationTest`: `RateLimitAcrossGatewaysTest`, `RedisOutageIntegrationTest`.
- `InMemoryRateLimiterWiring` puts the fake in every Spring test; `llmgw.test.rate-limiter`, default `memory`, turns it off. Both test `application.properties` point `llmgw.redis.uri` at a closed port, so a test cannot reach the dev Redis.
- Smoke: `tools/smoke/ratelimit.sh`. `GATEWAY2` adds the second gateway, `REDIS_FAULT=1` the outage.

## Decisions

- [ADR-026](../../DECISIONS.md#adr-026): what counts, the refusal, the headers, fail open. [ADR-008](../../DECISIONS.md#adr-008): Redis, the algorithm, the client.
- [RL-01 spec](../../specs/RL-01-team-rate-limits.md), ADR-RL-01-001 to -007: the draining bucket and the debt cap, one charge after the call, Redis's clock, a filter before the body, fail open at 100 ms, limits on the team's row, Lettuce alone.

## Gotchas

- The deadline must stay `Mono.timeout`: `withTimeout` resumes on a thread BlockHound does not watch ([bug](../bugs/team-store-timeout-resumes-on-default-executor.md)).
- Lettuce takes a short lock in `SharedLock.incrementWriters` and one in `DefaultEndpoint.validateWrite`. `RedisWriteBlockHoundIntegration`, a test fixture, allows those two. Without the first, BlockHound's error leaves Lettuce's writer count wrong and later writers spin without end.
- A command whose write races with a disconnect can be dropped without its future completing. Only the caller's deadline ends it, so no call may go without one.
- `V5MigrationIntegrationTest` "the applied versions are 1 to 5" fails on the next migration: move the test there and extend its set.
- A success must not reset the limit on outage lines ([bug](../bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md)).
