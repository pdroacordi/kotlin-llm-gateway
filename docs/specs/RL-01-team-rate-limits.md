---
id: RL-01
title: Per-team request and token limits in Redis, 429 with limit headers
status: done   # not-started | in-progress | done | blocked | skipped
needs: [GW-04, FND-02, COST-02]
owner: —
updated: 2026-12-29
references:
  - https://raw.githubusercontent.com/redis/docs/main/content/develop/programmability/eval-intro.md
  - https://raw.githubusercontent.com/redis/docs/main/content/operate/oss_and_stack/reference/cluster-spec.md
  - https://github.com/redis/redis/blob/8.0/src/script_lua.c
  - https://github.com/brandur/redis-cell/blob/master/README.md
  - https://github.com/upstash/ratelimit-js/blob/main/src/lua-scripts/single.ts
  - https://github.com/BerriAI/litellm/blob/main/litellm/proxy/hooks/parallel_request_limiter_v3.py
  - https://github.com/redis/lettuce/blob/7.5.2.RELEASE/src/main/java/io/lettuce/core/ClientOptions.java
  - https://github.com/redis/lettuce/blob/7.5.2.RELEASE/src/main/java/io/lettuce/core/protocol/DefaultEndpoint.java
  - https://github.com/redis/lettuce/blob/7.5.2.RELEASE/src/main/java/io/lettuce/core/protocol/SharedLock.java
  - https://github.com/redis/lettuce/blob/7.5.2.RELEASE/src/main/java/io/lettuce/core/SocketOptions.java
  - https://github.com/openai/openai-python/blob/main/src/openai/_constants.py
  - https://developers.openai.com/api/docs/guides/rate-limits
  - https://blog.cloudflare.com/counting-things-a-lot-of-different-things/
  - https://stripe.com/blog/rate-limiters
---

# RL-01: Per-team request and token limits in Redis, 429 with limit headers

## 1. Context and goal

All teams share one provider account per provider. Today one team's loop can use up its quota, and the others get `upstream_rate_limited` for it. VISION's pillar 3 wants limits per team on requests and tokens, enforced consistently across replicas, and its v1 scenario has one team hit its limit while another is unaffected.

After this item an operator gives a team a number of requests and of tokens per minute. Every replica enforces them from one bucket in Redis. A team over its limit gets 429 in OpenAI's shape, with `retry-after` and OpenAI's `x-ratelimit-*` headers, before the gateway reads the body.

A call's tokens are known only at its end. This item charges them then, once, so a token limit refuses the calls that come after an overrun, not the ones that cause it. Section 5 states the overshoot. RL-02 closes it by reserving first, on the same key and script.

The item also settles [ADR-008](../DECISIONS.md#adr-008) and proposes ADR-026, the contract that later items build on.

## 2. Scope

### In
- **Core:** team limits, the port `RateLimiterPort`, `TeamRateLimiter`, `GatewayError.RateLimited`, `Stage.RateLimit`.
- **Infra:** migration `V4`, the Redis connection, one Lua script, `RedisRateLimiter`, `BufferedTokenCharges`.
- **App:** `RateLimitWebFilter`, the headers, `PUT /admin/v1/teams/{teamId}/limits`, `llmgw.redis.*`, `llmgw.rate-limit.*`.
- **Failure:** a defined and tested behaviour with Redis down, hung, restarted or out of memory.

### Out
- Reserving tokens before a call and settling the difference (RL-02). "The seam for RL-02" in section 5 says what is ready for it.
- Concurrency limits, fairness under load, and more than "let it through" when Redis is down: a circuit breaker, a limit inside each replica (RL-03).
- Spend limits (COST-03). Limits per key, per model or per provider: no row asks for them.
- Limits on unauthenticated traffic: it has no team (GW-04, accepted risks).
- Metrics (OBS-02): the adapter counts, and OBS-02 exports the counts.
- A Redis Cluster or Sentinel client (OPS-02, OPS-03). The key layout is ready for Cluster.

## 3. Acceptance criteria

- [x] With N requests per minute and an idle bucket, N calls pass and call N+1 is a 429, on one gateway and split over two.
- [x] A team at its limit does not change any reply to another team.
- [x] Two keys of one team share one bucket.
- [x] The 429 is the row of section 4, with `retry-after`, and a call sent after that time passes.
- [x] A 429 costs one Redis round trip: no body read, no provider call, no ledger row.
- [x] A priced or unpriced answered call, a cancelled stream and a stream that failed after its first chunk are each charged once, with the ledger row's token count. A call with unknown usage is charged none.
- [x] A charge is never sent twice, a dropped connection included, and never delays or fails a reply.
- [x] With Redis stopped, calls pass with no limit headers and no added wait. With Redis hung, each passes within `timeout` of its usual time. Neither writes a line per call.
- [x] A limit set through the API holds at once on that replica, and within `refresh-interval` on another.
- [x] A team with no limit makes no Redis call and gets no limit headers, and the gateway starts without Redis.
- [x] The admission path passes BlockHound under concurrent load.
- [x] `./gradlew test` passes with no Docker daemon.
- [x] `verify-gates` green (coverage: core ≥ 80%, overall ≥ 70%)
- [x] Smoke scenarios in section 8 pass (`gateway-smoke`), report in `docs/knowledge/runs/`
- [x] Eval: n/a, no threshold or classifier learned from data
- [x] Living docs updated (`docs-update`), including the new `systems/rate-limiting`

## 4. Contract

### The refusal

The row FND-04 section 4 reserved:

| Condition | Variant | Status | `type` | `code` | `param` | `message` |
|---|---|---|---|---|---|---|
| No request left | `RateLimited(REQUESTS)` | 429 | `requests` | `rate_limit_exceeded` | null | `Your team reached its limit of requests per minute; retry later.` |
| No token left | `RateLimited(TOKENS)` | 429 | `tokens` | `rate_limit_exceeded` | null | `Your team reached its limit of tokens per minute; retry later.` |

- With both used up, the row is the one with the longer wait.
- `retry-after` (seconds) and `retry-after-ms`, rounded up, as on the other rows that have them. openai-python waits for it up to 120 s and otherwise backs off by itself, at most twice by default.
- **Against the provider's 429:** that one has `code` `upstream_rate_limited` and `type` `rate_limit_error`. A client branches on `code`. The provider's own `x-ratelimit-*` headers are still not relayed (GW-01).

### Headers

On every `/v1` reply to a team that has the limit, whatever its status, streams and 429s included:

| Header | Value |
|---|---|
| `x-ratelimit-limit-requests`, `x-ratelimit-limit-tokens` | the limit per minute |
| `x-ratelimit-remaining-requests` | requests left, this one counted |
| `x-ratelimit-remaining-tokens` | tokens left when the call was admitted. This call and others in flight are not in it. 0 while the team owes tokens |
| `x-ratelimit-reset-requests`, `x-ratelimit-reset-tokens` | time until the bucket is empty of use: `17ms` below a second, else whole seconds, `6s`, `1m0s`, rounded up |

These are OpenAI's names, and its "resets to its initial state" meaning. A limit the team does not have gives none of its three headers. All six are absent when the limit was not checked because Redis did not answer: absent means "not known", never "no limit".

### What counts

- **A request:** every authenticated call under `/v1`, embeddings and unknown paths included, whatever its result. A 429 of this limiter does not count, so a client that keeps retrying is not locked out by its retries.
- **Tokens:** `totalTokens` of each provider call that has a ledger row with tokens, cached input included: the number the client sees as `total_tokens`. An estimate counts as it is. Embeddings count.
- **A call larger than the whole limit** is admitted if the bucket has any room, and the team then owes the rest. Its size is not known before it ends.

### Admin API

`PUT /admin/v1/teams/{teamId}/limits` replaces both limits.

```json
{"requests_per_minute": 600, "tokens_per_minute": null}
```

- Both members are required. An integer sets the limit; null means the gateway's default, which is no limit unless configured. A missing or unknown member is a 400, so a typo cannot lift a limit in silence.
- Ranges: requests 1 to 1 000 000, tokens 1 to 1 000 000 000. New `InvalidRequest` messages, `code` `invalid_request`, `param` naming the member.
- Reply 200 with the team. 404 `team_not_found`, 503 `team_store_unavailable`, 405 with `allow: PUT`.

A team, wherever the API shows one, gains a member with what is stored, not the default in effect:

```json
{"id":"…","name":"search","created_at":"…","rate_limits":{"requests_per_minute":600,"tokens_per_minute":null}}
```

There is no "unlimited" value: where a default is configured, the largest number is the way to lift it. Taking a team off the air is what revoking its keys is for.

## 5. Design

### Algorithm

One bucket per team and limit that fills with use and drains at the limit's rate: `used` falls by `limit / 60 s`, continuously. A call is admitted if what it needs fits under the limit. It is the token bucket seen from the other side, and an absent key is an idle team, whatever its limit.

| | Precision | Redis memory per team | Charge at the end, and RL-02's refund |
|---|---|---|---|
| Fixed window counter | Up to 2x the limit across a window edge, even from a steady team | 1 counter per limit | A refund must find the window it came from |
| Sliding window log | Exact | One entry per request: 1 000 at 1 000 requests/min. For tokens, one weighted entry per call | A sum over entries at each decision |
| Sliding window counter | Approximate: assumes the last window was even | 2 counters per limit | An overrun is forgotten after two windows; a refund must find its window |
| GCRA | As the token bucket | 1 timestamp per limit | One subtraction, but see below |
| **Draining bucket** | A burst of up to the limit, then the rate: at most 2x the limit in any 60 s, and the limit over time | 1 number per limit, 1 shared timestamp | `used` plus or minus n, at any later time |

- **What decides:** a charge arrives late and can exceed the limit. The bucket carries the excess as debt, so the average holds; a window forgets it.
- **Against GCRA:** the same behaviour from one value. That value is an absolute time, about 1.8e15 in µs, where Lua's doubles resolve 0.25 µs; at 1 000 000 000 tokens/min a token is 0.06 µs. A count is also easier to read in Redis, and a changed limit keeps its meaning.
- **The burst is accepted and documented.** "600 per minute" allows 600 at once after a quiet minute, and 1 200 in the worst 60 s.

**Debt is capped at 5 minutes of the limit**, a constant. Without a cap one 1 000 000-token call on a limit of 1 000 blocks a team for 16 hours. Use beyond the cap is forgiven, so a team that overruns by more than 5 minutes' worth again and again gets more than its average. No public source for the number; RL-02 makes it rare.

### The token overshoot

Admission sees only calls that have ended. **Every call in flight when the bucket fills up has already been admitted, so the overshoot is the sum of their tokens.** With a limit of 10 000 tokens/min, 50 concurrent calls of 4 000 tokens use 200 000: 20 times the limit, inside one minute. The team is then refused for the 5 minutes of the cap.

Two more gaps have the same cause:
- A cancelled non-stream call has unknown usage (ADR-025) and is charged nothing.
- A charge arrives a moment after the reply, so the next call of a serial client can still be admitted.

A token limit alone therefore bounds use over time and not a burst. The request limit is exact and bounds how many calls can start, so the two belong together; the systems entry says so to operators.

### Modules and ports

| Module | Package | Holds |
|---|---|---|
| `gateway-core` | `.gateway.core.ratelimit` | `RequestsPerMinute`, `TokensPerMinute`, `TeamLimits`, `LimitKind`, `LimitState`, `Admission`, `RateLimiterPort`, `TeamRateLimiter` |
| `gateway-core` | `.gateway.core.team` | `TeamSettingsBook`, `TeamSettings`, `Team.limits`, `TeamStorePort.setLimits`, `.loadSettings`, `TeamAdminService.setLimits` |
| `gateway-core` | `.gateway.core.cost` | `UsageSinks`, which passes one event to several sinks |
| `gateway-core` | `.gateway.core.error`, `.trace` | `RateLimited` and its row; `Stage.RateLimit` |
| `gateway-core` `testFixtures` | `.gateway.core.ratelimit` | `InMemoryRateLimiter`, `RateLimiterContract` |
| `gateway-infra` | `.gateway.infra.redis` | `RedisConnection`, `RateLimitScript`, `Outcome`, `SilenceWatch`, `RedisRateLimiter`, `FailureCause`, `OutageLog`, resource `redis/rate_limit.lua` |
| `gateway-infra` | `.gateway.infra.ratelimit` | `BufferedTokenCharges`, `TokenChargeStats` |
| `gateway-app` | `.gateway.app.ratelimit` | `RateLimitWebFilter`, `RateLimitHeaders` |
| `gateway-app` | `.gateway.app.config` | `RedisProperties`, `RateLimitProperties`, `RateLimitConfiguration`, `RedisWarmup`, `TeamSettingsProperties`, `TeamSettingsConfiguration`, `SnapshotRefresher` |

```kotlin
// gateway-core, .gateway.core.ratelimit

/** Null: no limit of that kind. */
data class TeamLimits(val requests: RequestsPerMinute?, val tokens: TokensPerMinute?)

enum class LimitKind { REQUESTS, TOKENS }

/** [remaining] is never negative. [resetsIn]: until nothing is in use. */
data class LimitState(val limit: Long, val remaining: Long, val resetsIn: Duration)

sealed interface Admission {
    /** The team has no limit; nothing was asked. */
    data object Unlimited : Admission
    data class Admitted(val requests: LimitState?, val tokens: LimitState?) : Admission
    data class Refused(
        val by: LimitKind,
        val retryAfter: Duration,
        val requests: LimitState?,
        val tokens: LimitState?,
    ) : Admission
    /** The limiter did not answer: the call goes on (ADR-026). */
    data object Unchecked : Admission
}

/** One atomic step per call. Never throws for an outage, and never repeats a step that may have been applied. */
interface RateLimiterPort {
    /** Takes one request if a request and a token are left. */
    suspend fun admit(team: TeamId, limits: TeamLimits): Admission

    /** Adds [tokens], past the limit too. False: not known to be applied. */
    suspend fun charge(team: TeamId, limits: TeamLimits, tokens: TokenCount): Boolean
}

/** Limits by team, from the snapshot, with the defaults filled in. Reading it never suspends. */
class TeamRateLimiter(private val book: TeamSettingsBook, private val port: RateLimiterPort) {
    suspend fun admit(team: TeamId): Admission
    fun hasTokenLimit(team: TeamId): Boolean
    suspend fun charge(team: TeamId, tokens: TokenCount): Boolean
}
```

The arithmetic is in Lua, because reading, deciding and writing must be one step. Core keeps the types, the choice of limits and the meaning of an outage. `InMemoryRateLimiter` repeats the arithmetic for tests, and `RateLimiterContract` runs on both, so they cannot drift.

### Pipeline position

`RateLimitWebFilter`, at `HIGHEST_PRECEDENCE + 2`, right after `AuthWebFilter`. It acts when `TeamContext` is present, which is exactly on an authenticated `/v1` request, so there is no second path pattern to keep equal to auth's.

- **Before the body:** a refused team costs one round trip, not a 10 MB parse. GW-05 left the memory of parse trees open until this item limits a team.
- **Before routing and model resolution:** a 404 and a bad body count as requests. The limit is not per model, so nothing is lost.
- It sets the headers on the response before it goes on or throws, so they reach a stream, a handler's reply and the mapper's envelope alike, as auth does with `cache-control`.

### Where limits live

Postgres, on the team's row, is the source of truth. `V4__team_rate_limits.sql`, the item's only migration:

```sql
-- Null: the gateway's default. The ranges are those of RequestsPerMinute and TokensPerMinute.
ALTER TABLE teams
    ADD COLUMN requests_per_minute integer,
    ADD COLUMN tokens_per_minute   bigint,
    ADD CONSTRAINT teams_requests_per_minute_range CHECK (requests_per_minute BETWEEN 1 AND 1000000),
    ADD CONSTRAINT teams_tokens_per_minute_range CHECK (tokens_per_minute BETWEEN 1 AND 1000000000);
```

They reach the hot path as a snapshot ([catalog-snapshot-for-a-non-suspending-read](../knowledge/patterns/catalog-snapshot-for-a-non-suspending-read.md)): `TeamSettingsBook` holds the teams that have a limit, loaded before the server accepts requests, every `refresh-interval`, and after a local `PUT`. The charge at the end of a stream needs the limits too, where nothing may suspend. COST-01's `PriceCatalogRefresher` becomes a general `SnapshotRefresher(name, refresh)` with two users.

- **How fast a change applies:** at once on the replica that took the `PUT`, within 30 s on others. Use already in the bucket stays, so a raised limit gives room at once.
- **Postgres down:** the last snapshot stays. Before the first load only the defaults apply.

### Redis

One key per team. No other key in this item.

| Key | Type | Fields | TTL |
|---|---|---|---|
| `llmgw:rl:{<team id>}` | hash | `r`, `t`: requests and tokens in use, decimals; `ra`, `ta`: when each was written, µs, Redis time | until both are drained, plus 1 s: at most 6 minutes and 1 s after the last write |

- **Expiry loses nothing** as long as it is never earlier than the reset. A lowered limit breaks that, since the use then drains more slowly, so a refusal moves an expiry that is too early.
- **A limit the caller does not name** keeps its use and its time. A gateway whose snapshot does not have a new limit yet would otherwise clear what others charged. The key then never expires sooner than before, and is not deleted while such a use is stored.
- **Cluster:** one key per call, passed in `KEYS`. The braces are a hash tag, so the keys RL-02 and RL-03 add for a team fall in the same slot.
- **Memory:** about 200 bytes per team active in the last minutes, an estimate.

One script, `rate_limit.lua`, serves both operations:

```lua
-- KEYS[1]  llmgw:rl:{<team>}
-- ARGV     1, 2  limit of requests and of tokens per minute; 0: no such limit
--          3, 4  requests and tokens that must fit; 0: do not check
--          5, 6  requests and tokens to add; negative gives back
-- Returns  allowed (1 or 0), then for requests and for tokens: remaining, reset ms, wait ms
local WINDOW_US = 60000000
local MAX_WINDOWS = 6 -- one minute in use and five of debt
local ROUNDING = 1e-6 -- a level is stored with six decimals
local MARGIN_MS = 1000

-- Redis's clock: the only one all replicas share.
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000000 + tonumber(clock[2])
-- Each level has its own time, so a caller that does not know a limit yet leaves its bucket as it is.
local saved = redis.call('HMGET', KEYS[1], 'r', 'ra', 't', 'ta')

local function reset(level, limit) return math.ceil(level * 60000 / limit) end

local function bucket(field, used, at, limit, need, add)
  used, at = tonumber(used or 0), tonumber(at or now)
  if limit == 0 then return { limit = 0, held = used > 0, wait = 0, remaining = 0, reset = 0 } end
  local cap = limit * MAX_WINDOWS
  -- Never negative: after a failover the new primary's clock can be behind.
  local level = math.max(0, math.min(used, cap) - math.max(0, now - at) * limit / WINDOW_US)
  local over = level + need - limit
  local wait = 0
  if need > 0 and over > ROUNDING then wait = math.ceil(over * 60000 / limit) end
  return { field = field, limit = limit, level = level, after = math.max(0, math.min(level + add, cap)),
    wait = wait, ahead = at > now }
end

local r = bucket('r', saved[1], saved[2], tonumber(ARGV[1]), tonumber(ARGV[3]), tonumber(ARGV[5]))
local t = bucket('t', saved[3], saved[4], tonumber(ARGV[2]), tonumber(ARGV[4]), tonumber(ARGV[6]))
local allowed = r.wait == 0 and t.wait == 0
local held = r.held or t.held
local drained = 0
for _, b in ipairs({ r, t }) do
  if b.limit > 0 then
    if allowed then b.level = b.after end
    b.remaining = math.max(0, math.floor(b.limit - b.level + ROUNDING))
    b.reset = reset(b.level, b.limit)
    drained = math.max(drained, b.reset)
  end
end

local expiry = redis.call('PTTL', KEYS[1])
if allowed and drained == 0 and not held then
  redis.call('DEL', KEYS[1])
else
  for _, b in ipairs({ r, t }) do
    if b.limit > 0 and (allowed or b.ahead) then
      redis.call('HSET', KEYS[1], b.field, string.format('%.6f', b.level), b.field .. 'a', string.format('%.0f', now))
    end
  end
  -- A refusal writes only what no longer fits. Writing each time would round away a drain under six decimals, and
  -- comparing with the margin would do it each time.
  if allowed or r.ahead or t.ahead or expiry < drained then
    local ttl = drained + MARGIN_MS
    -- The use of a limit this caller did not name drains at a rate only the last expiry knows.
    if held then ttl = math.max(ttl, expiry) end
    redis.call('PEXPIRE', KEYS[1], ttl)
  end
end

return { allowed and 1 or 0, r.remaining, r.reset, r.wait, t.remaining, t.reset, t.wait }
```

| Operation | Must fit | Added |
|---|---|---|
| `admit` | 1 request, 1 token | 1 request, 0 tokens |
| `charge` | nothing | 0 requests, n tokens |

- **A refusal takes nothing.** Both limits are decided before either is taken, so a call refused for tokens uses no request. It writes only what no longer fits: a time ahead of the clock, and an expiry earlier than the reset. It must not write each time: a level has six decimals, so at a tiny limit and a high rate of refusals the time would advance while the drain rounds to nothing, and the team would wait for ever. The expiry is compared without its 1 s margin for the same reason.
- **Numbers:** a Lua number returned to Redis is cut to an integer, so every returned value is rounded in the script. The stored ones are formatted, since Lua's own `tostring` keeps 14 digits and a time has 16.

**Time comes from Redis,** through `TIME` in the script, against CLAUDE.md's injected `Clock`. That rule is for core, and core reads no time here. Two replicas a second apart would each see the other's writes as past or future and drain the bucket wrongly. Redis replicates a script's effects, not its text, so `TIME` before a write is allowed.

### The Redis client

`io.lettuce:lettuce-core`, version 7.5.2.RELEASE from Spring Boot 4.1.2's BOM, read from the cached `spring-boot-dependencies-4.1.2.pom`. A versionless alias in `libs.versions.toml`, for `gateway-infra` only. It is not in the Gradle cache yet, so the first build downloads it. Its own dependencies are Netty and Reactor, whose versions the BOM sets, and the pre-release `redis-authx-core` 0.1.1-beta2, which we do not use.

`RedisConnection` owns one connection, shared by every request, and CACHE-01 can use it. What it sets, and why:

| Setting | Value | Reason |
|---|---|---|
| `disconnectedBehavior` | `REJECT_COMMANDS` | The default queues commands while disconnected: every call would wait for its timeout, and charges would be sent later |
| `replayFilter` | everything | The default repeats a command whose write failed, and a repeated charge counts twice |
| `requestQueueSize` | 10 000 | The default has no bound, so a hung Redis would fill the heap |
| keep-alive | idle 5 s, every 1 s, 3 times | Notices a peer that vanished while the connection is idle; the default takes about 52 s. Linux sends no probe while a command is unacknowledged ([gotcha](../knowledge/gotchas/tcp-keepalive-does-not-run-while-data-is-unacknowledged.md)) |
| `SilenceWatch` | 5 s | Covers a connection in use: when nothing at all was read for 5 s after a command timed out, the channel is closed and Lettuce opens a new one. A late answer counts as heard, so a slow Redis keeps its connection |
| `maintNotificationsConfig` | `disabled()` | On by default; it sends a command that open-source Redis may not know |
| reconnect delay | at most 1 s | How long limits stay off after Redis returns |

- **Call:** `EVALSHA`, and on `NOSCRIPT` one `EVAL` with the text. That is safe to repeat: the script did not run.
- **Coroutines:** `Mono.fromFuture` of the async API, whose deadline does not cancel the command, so that a late answer is seen, and which gives the outcome as a value (`Outcome`), since Reactor logs a failure that comes after the deadline; then `Mono.timeout` over both attempts, then `awaitSingle`. Not Lettuce's Kotlin extension, which brings no deadline, and not `withTimeout`, which resumes where BlockHound does not look ([bug](../knowledge/bugs/team-store-timeout-resumes-on-default-executor.md)).
- **Thread:** one connection lives on one Netty thread, and an unconfined coroutine would go on there: every refusal in the process would be written by the thread that serves Redis. `publishOn(Schedulers.parallel())` moves it off. A body that has already arrived is then read and parsed there too, not on the event loop (U6).
- **BlockHound:** Lettuce's write path takes `SharedLock`, a `ReentrantLock`, so two event loops that write together can park for a moment. The lock guards a counter and is not held across I/O. The load test reports it, and also the lock of the `ArrayBlockingQueue` whose size `DefaultEndpoint.validateWrite` reads while connections are cut. `RedisWriteBlockHoundIntegration` allows `SharedLock.incrementWriters` and `DefaultEndpoint.validateWrite` by name, as the span queue did in OBS-01.
- **First connection:** `warmUp()` opens it at startup and runs the script once on a key of its own; if that fails, a coroutine retries every second. Lettuce reconnects by itself only after a first success. The start never waits more than `connect-timeout` and never fails.

### Charging a call

COST-02's `CallMeter` calls `UsageSink.record` once per provider call, for chat, streams, cancelled streams and embeddings, with the tokens the ledger stores. That is the one hook this item needs.

1. `UsageSinks(ledger, charges)` gives each event to the ledger's sink and then to `BufferedTokenCharges`.
2. `BufferedTokenCharges.record` skips an event with null usage and a team with no token limit, and puts the rest in a `Channel` of 10 000 with `trySend`. It does not suspend, block or throw.
3. One coroutine takes what is waiting, adds it up by team, and calls `charge` once per team.
4. A failure or a timeout is counted and dropped. **It is never retried:** after a timeout nobody knows whether it was applied, and a lost charge loosens a limit for a minute, while a double one refuses a team that did nothing.
5. `close()` writes what is waiting, for at most 1 s.

At most once holds because the meter reports a call once, the channel delivers once, and neither this code nor Lettuce repeats. It needs no key per call, which at 330 calls/s would be about 100 000 live keys.

### Where it touches COST-02

COST-02 is being built now; this spec takes it as built.

| What | In RL-01 |
|---|---|
| `CallMeter`, both services, `UsageEvent` | Used as they are. No change to `ChatCompletionService` or `EmbeddingService` |
| `UsageLedgerConfiguration` | The meter's sink becomes `UsageSinks`. `BufferedTokenCharges` does not implement `UsageSink`, so the bean stays unambiguous |
| `V3` | `V4` follows it. The version-set test moves to `V4MigrationIntegrationTest` |
| Reply headers | `x-gateway-cost-usd` and `x-ratelimit-*` do not meet |
| `ErrorReply`, `replicaArguments`, `@Primary` test wiring | Both items add to them. RL-01 starts after COST-02 is committed |
| `usage_unknown` | A row in the ledger, no charge here |

### The seam for RL-02

- **Script:** a reservation is "n tokens must fit, add n"; settling is "nothing must fit, add actual minus n", negative included. Both run today; `RateLimiterContract` covers them so they stay true.
- **Key:** the hash does not change. A refund that must be applied once and may be retried needs a marker per call, a second key such as `llmgw:rl:{<team>}:hold:<request id>:<call index>`, in the same slot.
- **Position:** an estimate needs the parsed body, so RL-02 reserves later than this filter. The filter's request check can stay, with "no tokens need fit".
- **For RL-02 to decide:** an estimate above the whole limit never fits, and the script would name a wait after which it still does not.

### Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant F as RateLimitWebFilter
    participant R as Redis
    participant S as Service and CallMeter
    participant B as BufferedTokenCharges
    C->>F: authenticated /v1 call
    F->>F: limits from the snapshot
    F->>R: EVALSHA: 1 request and 1 token must fit, take 1 request
    alt no room
        F-->>C: 429 rate_limit_exceeded, retry-after, x-ratelimit-*
    else room, or no answer within 100 ms
        F->>S: body, provider call
        S-->>C: reply, x-ratelimit-*
        S->>B: record(event), trySend
        B->>R: EVALSHA: add its tokens
    end
```

`docs/diagrams/sequence-chat-completion.md` is updated in step 8.

### Failure model

**Fail open.** The limiter protects fairness between teams that are already authenticated, and an outage of it should not become an outage of every team. Stripe's public write-up takes the same side. The cost: until Redis is back nothing holds a team below the provider's own limit. COST-03's budgets will not depend on Redis.

| Situation | Client | State |
|---|---|---|
| Redis refuses connections | Served, no `x-ratelimit-*`, no wait | Charges are lost and counted |
| Redis hangs | Served, after at most `timeout` (100 ms) more per call | As above. RL-03 adds a breaker so that not every call pays |
| Redis's host vanishes with no reset | As a hang, for about 5 s of calls; then unchecked with no wait until a new connection opens | `SilenceWatch` closes the connection. A Redis that hangs is left the same way |
| Redis restarts | The first call after it reconnects is checked again | Buckets are empty and debts are gone: each team gets at most one extra burst. No persistence: the state is minutes old by nature |
| Script cache lost (`NOSCRIPT`) | Nothing: one more round trip | |
| Failover to a replica | As a restart of the connection | Replication is asynchronous, so the last writes can be lost. A clock behind the old one drains nothing for that step, and the next step, a refusal too, counts from the new clock; one ahead drains too much, once |
| Redis out of memory, `noeviction` | Served unchecked: the script's write is refused | WARN |
| A bucket is evicted | One extra burst for that team | See below |
| The script has a bug | Served unchecked, ERROR once a minute | |
| Postgres down | The last limits hold | `PUT` gives 503 |
| Client leaves during admission | | The request may be counted |
| Process killed | | Charges waiting or in flight are lost: about one round trip's worth |
| Provider fails with no billed call | The reply of GW-01 | The request counts; no tokens |
| Broker | n/a | |

- **Timeout:** 100 ms for one decision, a `NOSCRIPT` retry included. A round trip on a local network is well below 1 ms; the value leaves room for a GC pause, and a false "no answer" lets one call through.
- **Retries:** none, except after `NOSCRIPT`.
- **Eviction:** this item needs no `maxmemory`. When CACHE-01 sets one, `volatile-ttl` is the wrong policy: buckets expire sooner than cache entries and would go first. An LRU policy keeps an active team's bucket.

### Observability

- **Span:** `rate_limit`, INTERNAL, child of the server span, by the recipe in [observability](../knowledge/systems/observability.md): `Stage.RateLimit`, a field `StageResult.admission`, the mapping branches, and a line in `OtelTracing.rehearse`. Only for a team that has a limit; without one there is no I/O and no decision.

  | Attribute | Value |
  |---|---|
  | `llmgw.rate_limit.outcome` | `allowed`, `refused`, `unchecked` |
  | `llmgw.rate_limit.kind` | `requests` or `tokens`, when refused |
  | `llmgw.error.code` | `rate_limit_exceeded`, when refused |
  | `llmgw.cancelled` | as on the other stages |

  A refusal is the stage working, so its status is unset. `unchecked` is unset too, since the call goes on. The charge has no span: it serves several requests, after they ended.
- **Counters:** `RedisRateLimiter.stats()` gives allowed, refused by kind and unchecked by cause; `BufferedTokenCharges.stats()` charged and lost by reason. OBS-02 exports them.
- **Logs:**
  - A refusal: the mapper's DEBUG line, as for any 4xx. Nothing above DEBUG, since a client could then write our log at will.
  - An outage: WARN `Rate limits not enforced: cause={} unchecked={} chargesLost={}`, at most once a minute, and INFO on recovery from an outage it warned about. A success does not reset the minute ([bug](../knowledge/bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md)).
  - `Team limits set: team={} requests={} tokens={}` at INFO.
- **Never recorded:** keys, paths, bodies, the Redis password or URI, a Redis error's text. A failure is logged by its class.

### Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.redis.uri` | `redis://${LLMGW_REDIS_HOST:127.0.0.1}:${LLMGW_REDIS_PORT:6390}` | `rediss://` for TLS. A URI with a user or a password stops the start: it could be printed |
| `llmgw.redis.username`, `llmgw.redis.password` | `${LLMGW_REDIS_USERNAME:}`, `${LLMGW_REDIS_PASSWORD:}` | From the environment only |
| `llmgw.redis.connect-timeout` | `2s` | Positive, at most 10 s |
| `llmgw.rate-limit.timeout` | `100ms` | One decision or charge. 1 ms to 1 s |
| `llmgw.rate-limit.default-requests-per-minute` | none | For a team whose own value is null. Same range |
| `llmgw.rate-limit.default-tokens-per-minute` | none | As above |
| `llmgw.team-settings.refresh-interval` | `30s` | The lag of a changed limit on other replicas. Positive, at most 5 m |
| `llmgw.team-settings.startup-timeout` | `10s` | The first load of the limits. Positive, at most 2 m |

The defaults are off, so an upgrade changes nothing until an operator sets a limit. Constants: 5 minutes of debt, 10 000 waiting charges, 1 s to write them at shutdown. The timeouts, sizes and debt have no public source; they are this project's judgment.

`gateway-app` still needs only Postgres to start. Redis adds no health indicator, because no Boot Redis starter is used, so a Redis outage does not take replicas out of a load balancer.

## 6. Reuse

- Patterns: [catalog-snapshot-for-a-non-suspending-read](../knowledge/patterns/catalog-snapshot-for-a-non-suspending-read.md), [port-fake-proved-by-a-shared-contract-test](../knowledge/patterns/port-fake-proved-by-a-shared-contract-test.md), [explicit-trace-with-typed-stage-facts](../knowledge/patterns/explicit-trace-with-typed-stage-facts.md), [one-error-funnel](../knowledge/patterns/one-error-funnel.md), [singleton-test-containers-mirroring-compose-images](../knowledge/patterns/singleton-test-containers-mirroring-compose-images.md).
- Code: `TeamContext`, `retryHeaders`, `AdminMembers`, `StoreGuard`, `PriceBook` as the model for `TeamSettingsBook`, COST-02's `CallMeter` and the shape of its `BufferedUsageSink`, `SharedRedis`, `isolatedGateway()`, `RevocationLagTest`'s second replica, `team-key.sh`. ARCH-1 and `checkCoreClasspath` already forbid `io.lettuce` in core.
- Gotchas: [blockhound-does-not-watch-dispatchers-default](../knowledge/gotchas/blockhound-does-not-watch-dispatchers-default.md), [integration-test-suite-has-no-test-resources](../knowledge/gotchas/integration-test-suite-has-no-test-resources.md), [dynamic-property-source-superclass-registers-last](../knowledge/gotchas/dynamic-property-source-superclass-registers-last.md), [spring-headers-set-in-a-write-flow-survive-a-first-signal-error](../knowledge/gotchas/spring-headers-set-in-a-write-flow-survive-a-first-signal-error.md), [reactor-resource-factory-stop-disposes-global-http-resources](../knowledge/gotchas/reactor-resource-factory-stop-disposes-global-http-resources.md).
- ADRs: ADR-004, -005, -006, -008, -014, -015, -016, -017, -021, -022, -023, -025, and ADR-026, proposed with this spec.

## 7. Execution plan

Eight steps, one commit's worth each, after COST-02 is committed. TDD: the named tests first, each seen red. Every step ends with `./gradlew test` green and no Docker.

- [x] **Step 1: types, fake and policy (core).** The types of `.ratelimit`, `InMemoryRateLimiter`, `RateLimiterContract`, `TeamSettingsBook`, `TeamRateLimiter`, `RateLimited` and its row.
  Tests: `TeamLimitsTest`, `InMemoryRateLimiterTest`, `TeamRateLimiterTest`, `ErrorReplyTest`.
- [x] **Step 2: the script and the client (infra).** Start with U1 to U4, which can change the design. Then `lettuce-core` in the catalog, `RedisConnection`, `rate_limit.lua`, `RedisRateLimiter`.
  Tests: `RedisRateLimiterIntegrationTest`, `RedisRateLimiterConcurrencyTest`, `RedisRateLimiterFailureIntegrationTest`, `RedisBlockHoundIntegrationTest`.
- [x] **Step 3: limits in Postgres.** `V4`, `Team.limits`, `setLimits`, `loadSettings`, in the store, the fake and `TeamStoreContract`.
  Tests: `TeamStoreContract` cases, `V4MigrationIntegrationTest`, `TeamAdminServiceTest`.
- [x] **Step 4: the admin route and the snapshot.** `PUT .../limits`, `rate_limits` on a team, `SnapshotRefresher` taken out of `PriceCatalogRefresher` with its tests unchanged.
  Tests: `AdminLimitsRouteTest`, `AdminRouteTest`, `SnapshotRefresherTest`.
- [x] **Step 5: the filter, the headers and the wiring.** `RateLimitWebFilter`, the properties, `RateLimitConfiguration`, and `InMemoryRateLimiterWiring` in both app test source sets, in one commit.
  Tests: `RateLimitRouteTest`, `RateLimitHeadersTest`, `StartupFailureTest` cases, `BlockHoundIntegrationTest`.
- [x] **Step 6: charging.** `UsageSinks`, `BufferedTokenCharges`, the meter's sink.
  Tests: `UsageSinksTest`, `BufferedTokenChargesTest`, `TokenChargeRouteTest`.
- [x] **Step 7: span, two gateways, outage.** `Stage.RateLimit` and its mapping.
  Tests: `SpanMappingTest`, `TraceTreeTest`, `RateLimitAcrossGatewaysTest`, `RedisOutageIntegrationTest`.
- [x] **Step 8: smoke and docs.** `tools/smoke/ratelimit.sh` and the run. `systems/rate-limiting`; the resolution of ADR-008 and ADR-026 in `DECISIONS.md`; CLAUDE.md's row, module list and the Redis line under Testing; the observability entry's tables; `auth-and-teams` for the new route; the comment on `redis` in `compose.yaml`; the ER and sequence diagrams; the glossary (`RateLimitPolicy` becomes `TeamLimits`); a pattern entry `one-lua-script-per-decision` with its INDEX line; the roadmap rows.

## 8. Tests

**How time is controlled.** The fake has an injected `TimeSource`. The script has no test-only argument: `RateLimiterContract` has an abstract `advance(duration)`, which the Redis version does by moving the stored `ra` and `ta` back with `HINCRBY`. For the script that is the same as time passing. Expiry is checked on `PTTL`, not by waiting. Tests on a real clock use limits whose drain during the test is below one unit, or allow for it by name.

**Core unit (TDD):**
- `RateLimiterContract`:
  - N of N pass and N+1 is refused; the wait is exact, 1 ms before it is refused, at it passes;
  - half a minute gives back half the limit; a minute all of it;
  - a refusal for tokens takes no request, and one for requests changes nothing;
  - both used up: the longer wait names the kind;
  - a charge past the limit is debt, `remaining` 0, and drains at the limit's rate; past the cap it is 6 minutes of the limit;
  - one limit null, and either; a raised limit gives room at once; a lowered one refuses, for at most 6 minutes;
  - 1 per minute and the two maxima; 10 000 small steps of time equal one large one;
  - for RL-02: n that fits is taken, n that does not is not; a negative charge gives back, and never below 0.
- `TeamRateLimiterTest`: stored over default; no limit asks the port nothing; no snapshot yet uses the defaults; an unknown team.
- `TeamSettingsBook`: as `PriceBookTest`: a failed refresh keeps the last, and a load that began before a write cannot hide it.
- `UsageSinksTest`: order; every sink gets every event.
- `ErrorReplyTest`: both rows, with `retry-after` rounded up.

**`gateway-infra`, `src/test`:** `BufferedTokenChargesTest`, on virtual time: one charge per event; several events of a team in one call; null usage and no token limit are skipped; a failed charge is counted and not repeated; a full buffer drops and counts, and `record` returns at once; `close()` writes what waits and ends within 1 s with a dead limiter; `charged + lost + waiting` equals what was recorded; one WARN a minute, not reset by a success.

**`gateway-app`, `src/test`**, on the fake:
- `RateLimitRouteTest`: the 429 body and headers; the provider and the body reader are not reached, proved with an invalid body that gets 429 and not 400; two keys of a team share, two teams do not; chat, stream, embeddings and a 404 count, and a 429 does not; headers on a 200, a stream, a 400 and a provider's 429, whose `code` stays `upstream_rate_limited`; `Unchecked` gives 200 and no headers; `/admin` and `/actuator` are not limited.
- `RateLimitHeadersTest`: `17ms`, `999ms`, `1s`, `6s`, `1m0s`, `6m0s`; one limit only.
- `TokenChargeRouteTest`: the charge equals the ledger's tokens for chat, embeddings, a stream, a cancelled stream and an estimate; none for a refused provider call and a cancelled non-stream call; a limiter that fails changes no reply.
- `AdminLimitsRouteTest`: each 400 with its `param`; 0, a fraction, a string, one over the maximum, a missing and an unknown member; 404, 405, 503; nulls clear.
- `StartupFailureTest`: each property out of range, and a URI with a password, naming the property and not the value.

**Integration (Testcontainers):**
- `RedisRateLimiterIntegrationTest : RateLimiterContract`; the `PTTL` rule; the key's hash slot for a hold key; `SCRIPT FLUSH` between two calls changes no result.
- `RedisRateLimiterConcurrencyTest`: two `RedisRateLimiter`s with a connection each, 400 concurrent admissions on a limit of 100 per minute: 100 pass, or 101 if the test took over 0.6 s. The same with 400 concurrent charges: the sum is exact.
- `RedisRateLimiterFailureIntegrationTest`, a private container: paused, `Unchecked` within `timeout` plus a margin; stopped, at once; restarted, checked again within 2 s. **A connection cut with a charge in flight:** a TCP proxy in the test drops the reply, reconnects, and the bucket holds the charge once.
- `RedisBlockHoundIntegrationTest`: 32 callers on `Schedulers.parallel()`, 20 000 admissions on one connection, and the first call of a cold connection. Planted by hand once: a `Thread.sleep` must fail it.
- `V4MigrationIntegrationTest`: applied versions are exactly 1 to 4; a team from before has nulls; each `CHECK` refuses its violation.
- `RateLimitAcrossGatewaysTest`, two contexts through `isolatedGateway()`: 60 calls split over both on a limit of 30, 30 or 31 pass; a limit set on one holds on the other within the interval.
- `RedisOutageIntegrationTest`: the gateway starts with Redis down and serves; Redis comes up and the limit holds; one WARN.

**Smoke scenarios (`gateway-smoke`),** `tools/smoke/ratelimit.sh`, with `gateway-app` on `local`, the mock, and compose Postgres and Redis. Each run creates its own teams, so buckets start empty. Pass rules allow one extra request for time that passes.

1. Limit 5 requests/min: five 200s with `remaining` 4 to 0, then a 429 with the exact row, `retry-after` and `x-ratelimit-reset-requests`.
2. During it, a second team's calls are 200 and a team with no limit has no `x-ratelimit-*`.
3. After `retry-after`, one call passes.
4. A second key of the first team is refused too.
5. An invalid body from the refused team: 429, not 400. The mock's counter does not move.
6. Tokens: limit 100; one chat over it passes; the next, after 200 ms, is a 429 of type `tokens`; `HMGET` in `redis-cli` shows `t` equal to the reply's `total_tokens`, less the drain.
7. The same for a stream, for a stream cut by the client, and for an embedding, whose replies carry the headers.
8. 30 concurrent chats on a small token limit: all admitted. The report states the overshoot. Informational.
9. A provider 429 from the mock: `upstream_rate_limited`, beside our headers with `remaining` above 0.
10. `PUT` raises the limit: the next call passes. A bad value: 400.
11. Two gateways, 8080 and a second on another port: 40 calls split over both on a limit of 20 give 20 or 21 200s.
12. `REDIS_FAULT=1`: Redis stopped, 50 calls are 200 in their usual time with no headers; paused, each takes at most 100 ms more; started again, the limit holds within 2 s; one WARN and one INFO, no ERROR; the stack restored as found.
13. No key, Redis URI or canary text in the log.
14. The existing scripts pass, and the p50 added by a limited team is reported against the last baseline.

**Eval (`ai-eval`):** n/a.

**Claims not yet run or read:**

| # | Claim | Basis | Settled by |
|---|---|---|---|
| U1 | The script does what its table says; nothing here was compiled or run | Plan only | Step 2 |
| U2 | With `REJECT_COMMANDS` and the replay filter, Lettuce never sends a written command twice | `DefaultEndpoint` cancels commands on a disconnect when it rejects, and applies the filter when it requeues; read through a summary of the source, not line by line | The cut-connection test |
| U3 | BlockHound reports `SharedLock` under load, and nothing else on Lettuce's path | `SharedLock` calls `lock.lock()`; no run | `RedisBlockHoundIntegrationTest` |
| U4 | `lettuce-core` 7.5.2 works with Netty 4.2.19 and Reactor 2025.0.8 from the BOM, with no other library | Its POM names Netty 4.2.13 and Reactor 3.6.6 | Step 2 |
| U5 | Extended keep-alive works on NIO on JDK 25, and notices a vanished peer | Lettuce's Javadoc: NIO sockets with Java 11 or newer | The review: 21.8 s when idle, and never while commands are sent. `SilenceWatch` covers the second case |
| U6 | After the filter's thread hop, the body still arrives on the connection's event loop, so parsing moves nowhere | How Reactor Netty is believed to deliver; not read | A thread-name check in `RateLimitRouteTest` |
| U7 | OpenAI's header names, `1s` and `6m0s` samples and "initial state" wording | A search summary of its rate-limit guide today; the page could not be opened from here | Open the page before step 5 |
| U8 | Stripe fails open; Cloudflare chose a sliding window counter | Search summaries of the two posts; the pages could not be opened. The decision does not rest on them | Prior art only |
| U9 | LiteLLM charges tokens after the call when reservation is off, and answers 503 on a Redis failure only if told to | Its limiter source, read in part today | Prior art only |
| U10 | About 200 bytes per bucket | Estimate | `MEMORY USAGE` in step 2 |

## 9. Success metrics

| Metric | Target | Measured by |
|---|---|---|
| Requests admitted over the limit, from an idle bucket, across two gateways | 0 beyond the drain | `RedisRateLimiterConcurrencyTest`, smoke 11 |
| Tokens charged against tokens in the ledger, Redis healthy | equal | `TokenChargeRouteTest`, smoke 6 and 7 |
| Token overshoot | reported, not bounded | smoke 8; RL-02's baseline |
| Latency added for a team with limits | one Redis round trip: below 1 ms at p50 locally | smoke 14; OPS-01 for p99 |
| Latency added for a team with none | inside the noise | smoke 14 |
| Added time per call, Redis stopped / hung | 0 / at most 100 ms | smoke 12 |

## 10. ADRs (local)

The resolution of ADR-008 and what other items rely on (what counts, fail open, the 429, the key) are proposed for `DECISIONS.md` as ADR-008's decision and ADR-026. These are the choices behind them. All are dated 2026-12-28.

### ADR-RL-01-001: A draining bucket per team, and debt up to five minutes
- **Context:** One structure must serve requests, tokens charged late, and RL-02's reservation and refund.
- **Options considered:** the five of section 5's table: A) fixed window, B) sliding log, C) sliding window counter, D) GCRA, E) a bucket with a level and a time. For debt: F) none, G) unbounded, H) capped.
- **Decision:** E and H. A and C tie a refund to a window and forget an overrun. B grows with traffic. D stores an absolute time that a Lua double cannot hold finely enough for tokens. F would let a team repeat its overrun every minute; G can lock a team out for hours.
- **Consequences:** Up to 2x the limit in one 60 s span. Above the cap, use is forgiven. Buys: RL-02 changes neither the key nor the script.

### ADR-RL-01-002: Tokens are charged after the call, once, with no retry
- **Context:** Usage is known at the end. Reserving is RL-02's.
- **Options considered:**
  - A) Charge an estimate of the input before the call and nothing after. Rejected: output is usually the larger part, and it would need the parsed body.
  - B) Wait for the charge before the reply ends. Rejected: it delays the client for our bookkeeping, and a cancelled stream has nobody to wait.
  - C) Retry a failed charge, made safe by a marker key per call. Rejected here: a key per call to save charges that matter for a minute. RL-02 needs the marker, since a lost refund there is a team's loss.
  - D) Charge once from COST-02's meter, through a buffer, and count what is lost.
- **Decision:** D.
- **Consequences:** The overshoot of section 5. Limit and ledger count the same tokens. In an outage charges are lost, when limits are off anyway. Buys: no change to the services, and nothing on the reply's path.

### ADR-RL-01-003: Redis's clock
- **Options considered:** A) the JVM's `Clock` as an argument: simple to test, but replicas disagree, and the bucket drains by the difference. B) `TIME` inside the script.
- **Decision:** B.
- **Consequences:** Tests move the stored time and not the clock. A step of Redis's clock costs at most one wrong drain. Buys: one time for all replicas.

### ADR-RL-01-004: A filter before the body
- **Options considered:** A) in the core services, beside the model call: every body is parsed first, and a wrong path is free. B) in each handler: a new route can forget it. C) a filter after auth, scoped by `TeamContext`.
- **Decision:** C.
- **Consequences:** Bad requests count. RL-02 needs a second step after the parse. The hop to `Schedulers.parallel()` stays: a body that has already arrived is parsed there. That is accepted, because the workers are non-blocking and as many as the event loops, and because the script's timeout sits before the hop: a busy worker makes a deadline late, never false. Buys: a refused team costs one round trip.

### ADR-RL-01-005: Fail open, with a 100 ms deadline
- **Options considered:** A) refuse with 503: a cache-grade store becomes able to stop every team. B) limits inside each replica during an outage: better, but it needs a share per replica and a way back; RL-03's. C) let calls through.
- **Decision:** C. A hung Redis costs each call 100 ms until RL-03's breaker.
- **Consequences:** An outage removes the protection of the provider's quota. The WARN, the span and the missing headers show it. Buys: the gateway starts and serves without Redis.

### ADR-RL-01-006: Limits on the team's row, read from a snapshot
- **Options considered:** A) joined into the key lookup and its 30 s cache: no second load, but the charge has no key, and a change must drop every key of the team. B) stored in Redis: one place, but a restart would lose them. C) in configuration: a restart per change. D) columns on `teams` and a snapshot.
- **Decision:** D, with defaults in configuration that are off.
- **Consequences:** One more small query every 30 s per replica, and a third load at startup (COST-06). Buys: the limits are readable where nothing may suspend.

### ADR-RL-01-007: Lettuce alone, no Spring Data Redis
- **Options considered:** A) Boot's reactive Redis starter: configuration and a template for free, plus a health indicator that would take replicas out in an outage, and the client options above set through customizers. B) Jedis: blocking. C) `lettuce-core` in `gateway-infra`, wired by hand, as the OpenTelemetry SDK is.
- **Decision:** C.
- **Consequences:** We own the first connect and its retry. Buys: one library, seen by one package.

## 11. Log

Append-only, newest at the bottom.

### 2026-12-28: Plan
- **Who:** gateway-architect
- **Done:** this spec. The resolution of ADR-008, ADR-026 and the roadmap rows were drafted outside the tree, because COST-02 is being built in it.
- **Decisions:** ADR-RL-01-001 to -007. The orchestrator put reservation and settlement in RL-02 and the deeper Redis-down behaviour in RL-03. Read today: the Redis scripting and Cluster pages, Redis's `script_lua.c`, Lettuce 7.5.2's `ClientOptions`, `SocketOptions`, `DefaultEndpoint`, `SharedLock` and POM, the redis-cell README, Upstash's scripts, part of LiteLLM's limiter, openai-python's constants. OpenAI's guide and the Cloudflare and Stripe posts could not be opened from this session and were seen as search summaries only.
- **Next:** COST-02 committed, then step 1.

### 2026-12-28: Implementation started
- **Who:** orchestrator (`feature-loop`)
- **Done:** Spec reviewed and accepted; ADR-008 settled and ADR-026 added in `DECISIONS.md`; roadmap row `[~]`.
- **Decisions:** The snapshot is named for its future: `TeamSettingsBook` (in `.gateway.core.team`), `loadSettings` and `llmgw.team-settings.*`, because CACHE-01 puts the team's cache lifetime in the same snapshot.
- **Next:** Step 1.

### 2026-12-28: Steps 1 to 7 and the smoke script
- **Who:** implementation subagent
- **Done:** Steps 1 to 7, and `tools/smoke/ratelimit.sh`, which has not run. The module table of section 5 names the classes as built.
- **Decisions:**
  - `GatewayError.RateLimited` and `Overloaded` share a sealed parent `RetryLater`, so `toReply` stays within detekt's complexity limit.
  - `loadSettings` returns `TeamSettings(team, limits)`, which CACHE-01 can extend. `SnapshotRefresher` takes a `Snapshot(name, missing, refresh)`; `PriceCatalogRefresher` is a subclass of it, so its tests and logger name did not change.
  - `RateLimitScript` runs the script, `FailureCause` sorts failures, `OutageLog` limits the lines, `RedisWarmup` retries the first connection. `LossCounter` of COST-02 takes its log line as a parameter and serves `BufferedTokenCharges` too.
  - Lettuce's per-command timers are off (`timeoutCommands(false)`): the caller's `Mono.timeout` is the one deadline.
  - `logging.level.io.lettuce.core: off`: its reconnect watchdog warns with the address every 10 s of an outage.
  - `BufferedTokenCharges` warns by itself, once a minute for each reason, only for what the limiter cannot see: `buffer_full`, `closed`, `shutdown`.
  - `llmgw.redis.uri` also refuses a query, which can carry a password.
- **Read narrowly:**
  - A reset of zero is `0ms`. The contract gives `ms` to all below a second.
  - The contract test allows a wait 1 ms longer than exact, because the script rounds the stored use to six decimals.
  - The limits of `PUT` must be JSON integers: `1.0` is a 400.
  - The 404 of a team ID that is no UUID comes before the 400 of a bad body.
- **Claims:**
  - U1 true: `RateLimiterContract` passes on the script and on the fake.
  - U2 true in the cut-connection test, and read in the 7.5.2 source. A command whose write races with a disconnect can be dropped without its future completing; the caller's deadline ends it. With the two options removed, that test and the stopped-Redis test fail.
  - U3 half true: BlockHound reports `SharedLock`, and also a queue lock in `DefaultEndpoint.validateWrite`. Both are allowed by name. Without the first allowance the thrown error corrupted Lettuce's writer count and later writers spun without end. A planted `Thread.sleep` fails the test.
  - U4 true: Netty and Reactor from the BOM, no other library declared.
  - U5 not tried, as planned.
  - U6 **false:** a body that has already arrived is parsed on the `parallel` thread the hop chose. Those threads are as many as the event loops, non-blocking and watched by BlockHound, but Reactor's timers share them. Accepted here; hopping back to the connection's event loop is the alternative.
  - U7 **open:** `developers.openai.com` does not resolve from this session, so the names and samples still rest on the search summary.
  - U8 and U9 are prior art only and were not pursued.
  - U10: 123 bytes by `MEMORY USAGE`.
- **Found:** `AnthropicBlockHoundIntegrationTest` (FND-07) failed in both full `integrationTest` runs, one stream in 2000, and passed alone and in the full run that `koverVerify` started. Its log has no stack, so the cause is inferred from the gotcha. `MockProviderImageTest` failed once because its image was gone after the build, and passed since; two test JVMs building the same image is a guess.
- **Next:** the review, the smoke run, then the docs of step 8.

### 2026-12-28: Review fixes
- **Who:** implementation subagent
- **Done:** the five findings of the review, each with a test seen red ([1](../knowledge/bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic.md), [2](../knowledge/bugs/rate-limit-refusal-leaves-a-bucket-that-no-longer-fits.md), [3](../knowledge/bugs/gateway-with-old-settings-erases-token-debt.md), [4 and 5](../knowledge/bugs/rl-01-tests-pass-without-the-behaviour-they-name.md)).
- **Decisions:**
  - `SilenceWatch` is the only new mechanism. It covers a vanished host on any transport and a hung process, which `TCP_USER_TIMEOUT` does not, and needs no native library. It is reached through Lettuce's public `NettyCustomizer`, which gives the channel to close.
  - The hash has a time per bucket, `ra` and `ta`, instead of `at` (orchestrator's decision). No migration: no released version wrote the old layout.
  - A corrected refusal stores a level only with a time that was ahead, and otherwise moves only the expiry.
  - U6 stays as built; ADR-RL-01-004 has the reason.
- **Claims:** U5 settled by the review. U10: 137 bytes with the two times.
- **Found:** `RateLimitAcrossGatewaysTest` failed at random on the park in Netty's allocator of FND-07, with its stack: `StampedLock.writeLock` < `AdaptivePoolingAllocator$Magazine.free` < `tryExpandMagazines` < `allocate`, here while a 429 was written on a `parallel` thread. One call of 60 got a 500. With four calls at a time it failed in 6 of 14 runs, each with this stack; one at a time in 0 of 14, so the test now does that, and `RedisRateLimiterConcurrencyTest` covers concurrency over two connections. Any BlockHound suite can meet the park until FND-07 allows it by name.
- **Next:** the smoke run, then the docs of step 8.

### 2026-12-28: Smoke fixes
- **Who:** implementation subagent
- **Done:** the three findings of the [smoke run](../knowledge/runs/2026-12-28-smoke-ratelimit.md), each with a test seen red.
- **Decisions:**
  - `Outcome` turns how a command or a connection attempt ended into a value before Reactor sees it, and it is unwrapped after the deadline ([gotcha](../knowledge/gotchas/mono-from-future-logs-a-failure-after-the-deadline.md)). No logger level and no Reactor hook changed.
  - `BufferedTokenCharges.close()` also reports `failed`. With Redis hung, the charges at a shutdown end by their own 100 ms deadline, not by the 1 s cap, so they were counted as `failed`, whose only line was the limiter's, once a minute. Their line counts calls since the start; the limiter's `chargesLost` counts charges asked for.
- **Next:** the smoke run again.

### 2026-12-29: Smoke and docs
- **Who:** orchestrator, `gateway-tester`, docs subagent
- **Done:** the [smoke run](../knowledge/runs/2026-12-28-smoke-ratelimit.md) and its re-run: `ratelimit.sh` 42 PASS on two gateways and 54 with `REDIS_FAULT=1`. With packets dropped the connection was given up after 5.1 s and limits were back about 1 s after the network. A limited team pays 0.41 to 0.49 ms at p50 (target below 1 ms). Living docs of step 8.
- **Decisions:** the stop line for failed charges is now `Token charges not confirmed by Redis since the start: calls={}`. The re-run showed the old wording, `lost=50`, after an outage in which Redis had applied every charge. This wording changed after the re-run and is covered by `BufferedTokenChargesTest` only.
- **Found:** COST-01's `PriceRefreshAcrossReplicasTest` failed once in the last full build. It asserts that a shutdown fails no refresh, but read the whole output, and the first gateway's cold connection had passed the store's deadline during the start, which is allowed and tried again. It now reads only what follows the start.
- **Not verified:** OpenAI's header names and formats (U7), Redis out of memory, a real failover, TLS.
- **Next:** FND-07, then CACHE-01. Token reservation is RL-02; 30 calls at once used 4200 tokens on a limit of 100 a minute.
