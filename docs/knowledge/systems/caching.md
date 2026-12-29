---
id: systems/caching
type: system
title: Caching: exact response cache per team in Redis, keyed by an HMAC of what is sent to the provider, off until a team has a lifetime, every failure a miss
status: active
tags: [cache, redis, lettuce, hmac, teams, headers, eviction, privacy, fail-open]
related: [patterns/cache-key-from-what-is-sent, patterns/typed-core-with-json-extras, patterns/catalog-snapshot-for-a-non-suspending-read, patterns/port-fake-proved-by-a-shared-contract-test, patterns/explicit-trace-with-typed-stage-facts, patterns/one-error-funnel, systems/rate-limiting, systems/auth-and-teams, systems/cost, systems/observability, systems/provider-adapters, systems/request-context-and-errors, systems/local-stack, bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic, bugs/reporting-span-exporter-logs-every-flap-of-the-collector, bugs/team-store-timeout-resumes-on-default-executor, bugs/cache-stores-an-anthropic-answer-whose-end-is-unknown, bugs/cache-log-says-answering-again-while-writes-are-refused, bugs/cached-reply-lifetime-starts-after-the-queue, gotchas/mono-from-future-logs-a-failure-after-the-deadline, gotchas/blockhound-does-not-watch-dispatchers-default, gotchas/json-number-literals-normalise-through-big-decimal, gotchas/spring-jackson-encoder-logs-the-value-at-debug]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKey.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKeys.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheLookup.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CachedReply.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/ResponseCache.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/ResponseCachePort.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ChatCompletionService.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/team/TeamSettingsBook.kt
  - gateway-core/src/testFixtures/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/InMemoryResponseCache.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisResponseCache.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/OutageLog.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/cache/BufferedReplyWrites.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/cache/ReplySize.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/cache/ReplyWriteStats.kt
  - gateway-infra/src/main/resources/db/migration/gateway/V5__team_response_cache.sql
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/cache/CacheHeaders.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/cache/CachedReplyJson.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/chat/ChatHandler.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/AdminHandler.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/CacheConfiguration.kt
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/CacheProperties.kt
  - deploy/compose.yaml
  - tools/smoke/cache.sh
---

## Summary

An operator gives a team a cache lifetime with `PUT /admin/v1/teams/{teamId}/cache`. A non-stream chat equal to an earlier one of that team is then answered from Redis, with no provider call, no ledger row and a cost of 0. `x-gateway-cache` says `hit`, `miss` or `bypass`. The cache is off for a team with no lifetime, and with Redis away every lookup is a miss. Built: CACHE-01, the exact cache. Semantic lookup is CACHE-02, streams are CACHE-04; embeddings are not cached (CACHE-05).

## Contract (never break)

1. Two requests share a key only if the gateway would send the provider the same request. The key covers the team, the resolved provider and model, the messages and every other member, unknown ones included, but `metadata`, `user`, `safety_identifier`, `prompt_cache_key` and the stream members. `CacheKeysTest`, `CacheKeyUpstreamOracleTest`.
2. A new field on a request type fails the build until someone decides whether the key covers it. `CacheKeyCoverageTest`.
3. A change to the key's encoding, to the entry's form, or to what an adapter sends or reads for the same call raises `VERSION` in `RedisResponseCache`. `CacheKeyGoldenTest` and `CachedReplyGoldenTest` catch the first two. Nothing catches the third.
4. A hit never crosses teams; all keys of one team share its entries. `CacheRouteTest` "two teams that send the same request do not share an answer", "two keys of a team share an answer".
5. Off until a team has a lifetime. Off, the team causes no cache call to Redis and gets no cache header or span. `ResponseCacheTest` "a team with the cache off is asked nothing and has no span".
6. Only a complete answer with reported usage, from the provider and model in the key, is stored. Never an error, or a cut, filtered, refused or empty reply. `StorableReplyTest`, `StorableAnswersTest`, `ResponseCacheTest` "a reply of another provider or model does not take the key".
7. The prompt is never stored, and no prompt or reply text is in a key name, a log line or a span. `CacheNoLeakIntegrationTest`. The entry holds the reply, which can repeat the prompt.
8. An outage, a timeout and an unreadable entry are each a miss, and change no status or body. The start does not need Redis. `CacheOutageIntegrationTest`, `CacheRouteTest` "an outage and an unreadable entry are each a miss with a normal answer".
9. A write never delays a reply, is never retried, and waits in bounded memory. `BufferedReplyWritesTest`.
10. A hit returns the stored body byte for byte. It counts one request and no tokens, and has no ledger row and no `chat` span. `CacheEndToEndTest`, `CacheRouteTest` "a hit uses one request and no tokens, and leaves no ledger row", `TraceTreeTest`.
11. A request can shorten or refuse caching, never extend the team's lifetime. `ResponseCacheTest` "the client's lifetime is cut to the team's".

## The contract for clients

| Request header | Effect, for a team with the cache on |
|---|---|
| none | Read, and store the reply of a miss |
| `cache-control: no-cache` | Not read. The new reply replaces the entry only if it may be stored; if not, the old entry stays and answers the next plain request |
| `cache-control: no-store` | This reply is not stored. A stored one can still answer |
| `cache-control: no-cache, no-store` | Full bypass |
| `cache-control: max-age=N` | An entry older than N seconds is a miss, whose reply is stored. `max-age=0` is `no-cache` |
| `x-gateway-cache-ttl: N` | Store this reply for N seconds, at most the team's lifetime |

- Directive names ignore case, several lines are one list, and an unknown directive is ignored, `only-if-cached` included. A `max-age` that is not a whole number is `no-cache`; of several, the smallest holds. `pragma` is not read.
- An `x-gateway-cache-ttl` that is not one integer from 1 to 86400 is a 400 `invalid_request` on every chat, cache on or off, streams included.

| Response header | On a 200 to a non-stream chat of a team with the cache on |
|---|---|
| `x-gateway-cache` | `hit`; `miss`: asked, with nothing usable, an outage included; `bypass`: not read, by the client's directive or because of the request |
| `age` | On a hit only: whole seconds since the reply was stored |
| `x-gateway-cost-usd` | `0` on a hit |

- No `x-gateway-cache` means the cache had no part: off, a stream, an embedding or an error.
- On a hit `x-request-id` is new, and `x-gateway-deployment` names the deployment that gave the stored reply. `id`, `created` and `usage` in the body are the first call's, so `id` is not unique per request and a client that sums `usage` counts hits as paid.
- A request with the member `web_search_options` is a `bypass` and is not stored: its answer depends on when it is asked. A model that searches with no such member cannot be told apart, so its clients send `no-store`.
- `temperature` does not matter. A client that samples on purpose sends `no-cache`.

## How it works

- **Position** (`ChatCompletionService.complete`): after auth, the request limit, the body and model resolution, before the `chat` span and `CallMeter`. A hit returns `ChatOutcome.Replayed`. Otherwise `ResponseCache.offer` runs after the span and the usage event, so a bug in the cache cannot record a call twice, and before the reply is written, so a client that leaves then does not lose the entry.
- **Key** (`CacheKeys`, [pattern](../patterns/cache-key-from-what-is-sent.md)). HMAC-SHA-256 over a tagged encoding of the parsed `ChatCall`. Members are sorted on the request, a message and a text part. Deeper, the client's order counts: a schema's order is text to the model. Numbers count by their literal, so `1` and `1.0` differ, and so do `null` and absent. The client's alias and the deployment ID are not in the key.
- **Secret.** Derived from `llmgw.auth.hmac-secret` by one HMAC over a label, so a key name does not confirm a guessed prompt. Replicas share entries only with the same secret; another secret is an empty cache.
- **Lookup** (`ResponseCache.lookup`). The lifetime comes from `TeamSettingsBook`. An entry older than `max-age` or than the team's lifetime now is `expired`, so a shortened lifetime holds for what is already stored. A read does not extend an entry.
- **What is stored** (`unstorable()` in `CachedReply.kt`). Every choice ends in `tool_calls`, or in `stop` with text; the adapter knew the end (`ProviderResult.Completed.endKnown`: Anthropic's unknown or missing `stop_reason` is `stop` for the client and is not stored); none has a `refusal` that is not null; the provider reported usage. `offer` also checks the provider and model against the key, and asks the team's setting again.
- **Entry** (`CachedReplyJson`). JSON of the domain types: deployment, completion, usage with its billing detail, and the time it was stored. A missing or mistyped member makes the entry unreadable.
- **Writing** (`BufferedReplyWrites`). A reply that cannot fit in `max-entry-size` is dropped before the queue. A queue of 64 takes the rest by `trySend` and drops when full. One coroutine on `Dispatchers.Default` encodes, checks the size in bytes, asks the team's setting once more, and stores with the shorter lifetime less the whole seconds the reply waited, or drops it when none is left. One `SET` has 1 s (`RedisResponseCache`). `close()` drops what waits.
- **Redis** (`RedisResponseCache`). A `RedisConnection<ByteArray>` of its own, with its own `RedisClient` and two I/O threads. Redis answers one connection in order, so on a shared one a large reply would hold back the limiter's decision; and `SilenceWatch` needs a client per connection to know its channel. The options, the 5 s silence rule and the hop to `Schedulers.parallel()` are those of [rate-limiting](rate-limiting.md).
- **Start.** A second `RedisWarmup` opens the connection and reads once, for at most `connect-timeout`. The two warm-ups run in turn, so a start without Redis waits up to twice that, 4 s by default.

| Redis key | Type | Value | Expiry |
|---|---|---|---|
| `llmgw:cache:v1:{<team id>}:<64 hex>` | string | the entry, at most `max-entry-size` | the smaller of `x-gateway-cache-ttl` and the team's lifetime, less the wait in the queue, set by the same `SET ... EX` |

The braces are a Cluster hash tag: a team's entries share one slot. The hash takes 8 µs for 2 000 characters, 0.33 ms for 100 000 and 3.3 ms for 1 million, on a 2.3 GHz Xeon (CACHE-01, claim U6). It runs on the request's thread.

## Turning it on

Entries are replies in clear text in Redis. The gateway does not encrypt them: the network and disk around Redis are the operator's, and `rediss://` is supported.

```bash
curl -sS -X PUT http://127.0.0.1:8080/admin/v1/teams/<team id>/cache \
  -H @<file with the admin Authorization header> -H 'Content-Type: application/json' \
  --data '{"ttl_seconds": 3600}'
```

- An integer from 1 to 86400 turns the cache on, `null` turns it off. A missing, mistyped or unknown member is a 400. There is no gateway-wide default.
- A team shows it as `"response_cache":{"ttl_seconds":3600}`, or `null` when off.
- It holds at once on the replica that took it and within `llmgw.team-settings.refresh-interval` on the others.
- Turning it off stops reads and new writes and deletes nothing. Entries that have not expired answer again if the cache is turned on again.

## Deleting a team's data

Every entry goes by itself at its expiry, at most 24 hours after it was stored. Revoking a key deletes nothing. To delete now:

```bash
curl -sS -X DELETE http://127.0.0.1:8080/admin/v1/teams/<team id>/cache/entries \
  -H @<file with the admin Authorization header>
```

- 200 with `{"deleted": 124}`, for entries of every version, with the cache on or off. It reads no team, so it works with Postgres down, and an unknown team gives 0.
- It runs `SCAN` over the whole Redis and `UNLINK`s what matches, for at most 30 s. A failure is 503 `response_cache_unavailable`; part may be deleted, and repeating is safe.

**A delete alone is not final:** a call under way stores its reply after it. To clear a team for good:

1. `PUT` with `null`. This replica stores nothing more; every other replica still stores until its next refresh.
2. Wait `refresh-interval` plus a second, 31 s by default. The second is for a `SET` already sent.
3. `DELETE .../cache/entries`. Repeat it: `{"deleted": 0}` confirms it.

A replica that cannot reach Postgres keeps its last settings with no age limit, and so keeps storing. Its log has WARN `Team settings not refreshed`; wait for its recovery before step 3.

## Sizing Redis

The limiter's buckets share this Redis. `deploy/compose.yaml` runs it with `--maxmemory 384mb --maxmemory-policy allkeys-lru`, under a container limit of 512 MB. A deployment sets both itself.

- **Never `noeviction`.** A full cache would make Redis refuse writes, and the limiter's script is a write: limits would be off.
- **Not `volatile-ttl`** (buckets expire soonest, so go first) **nor LFU** (a new bucket has a low count). `volatile-lru` works while every key has an expiry, which is so today.
- **An active bucket survives while memory turns over slowly.** Redis's LRU clock counts seconds. A bucket in use survived five turnovers of 10 MB at 3 s each (`RedisResponseCacheFailureIntegrationTest`); with a turnover within 1 to 2 s it was evicted (seen by the implementer, in no test; CACHE-01, claim U8). An evicted bucket gives its team one extra burst.
- **Arithmetic:** 384 MB hold about 49 000 entries of 8 KB, before Redis's own overhead. At 330 misses/s that turns over in about 2 minutes, and a bucket idle for longer can go.
- One team's entries can push out another's. That costs hits, never a wrong answer.

## Failure behaviour

**Fails open**, always as a miss.

| Condition | Client | State |
|---|---|---|
| Redis refuses connections | `miss`, no wait | The write is dropped and counted |
| Redis hangs | `miss`, at most `lookup-timeout` (50 ms) later, on top of the limiter's 100 ms for a team with limits | After 5 s with no answer the connection is dropped, and calls then fail at once until a new one is up |
| Redis restarts | `miss` until entries return | Empty |
| Redis full | None | `allkeys-lru` evicts. Under `noeviction` the write is refused and counted, and reads go on |
| Entry cut or corrupt | `miss` | The new reply replaces it. WARN |
| Entry of another version | `miss` | Another key name; expires by itself |
| Clocks of two replicas differ | `age` is off by the difference, never negative | `max-age` is as exact as the clocks |
| Client leaves during the lookup | | The provider is not called |
| Provider down | A hit is served; a miss gets the provider's error | |
| Postgres down | The last setting holds | `PUT` gives 503 `team_store_unavailable`; `DELETE` works |
| Identical requests at the same time | Each calls the provider | The last write is kept (ADR-CACHE-01-008) |
| Process killed | | Waiting writes are lost |

**Logs**, each at most once a minute unless noted:
- WARN `Response cache not answering: cause={} lookups={} writesNotConfirmed={}`, and INFO `Response cache answering again: ...` on recovery from an outage it warned about. An outage that a `SET` reported ends only with a `SET` that worked, because a full Redis still answers reads. "Not confirmed" because Redis may have applied a write that timed out.
- WARN `Unreadable cache entries: count={}`.
- ERROR for a bug: `Response cache not answering because of a bug: cause={}`, `Replies not cached because of a bug: cause={} replies={}`. ERROR once, `Replies are not cached until a restart: the writer stopped`, for a JVM `Error` in the writer.
- Per call of the operator: INFO `Team cache set: team={} ttlSeconds={}`, INFO `Team cache entries deleted: team={} deleted={}`, WARN `Team cache not fully deleted: team={} deleted={} cause={}`.

**Counters.** `ResponseCache.stats()`: lookups by outcome, bypasses, replies not stored by reason (`INCOMPLETE`, `REFUSAL`, `USAGE_UNKNOWN`, `OTHER_MODEL`, `TURNED_OFF`). `BufferedReplyWrites.stats()`: offered, stored, waiting, dropped by reason (`TOO_LARGE`, `BUFFER_FULL`, `TURNED_OFF`, `EXPIRED`, `FAILED`, `SHUTDOWN`). Nothing exports them until OBS-02. The `cache_lookup` span, which tells `miss`, `expired`, `corrupt` and `unavailable` apart, is in [observability](observability.md).

## Known limits

- **Identical concurrent misses are not joined**, so a burst on a cold key is paid in full.
- **The next equal request can miss**, because a write follows its reply.
- **A changed `base-url` or `default-max-tokens` is not in the key.** Delete the entries or wait for their expiry.
- **An image given as a URL is keyed by the URL,** not by its content. If the image behind it changes, the old answer is given until the entry expires. Send `no-cache`, a URL that names the version, or the image as data.
- **A client that reorders nested members gets misses.** Order counts below the three sorted levels.
- **Two end users of a team share an answer**, since `user` is not in the key. `age` tells the second that somebody asked.
- **A `user` or `safety_identifier` that is not a string** is a 400 on Anthropic, but can get a hit, because the key leaves both out.
- **What a hit saved is not recorded.** The entry keeps the usage to price it (COST-03).
- **The memory of a full queue is an estimate:** 64 x 256 KB, about 16 MB of text and perhaps twice that in the heap. Not measured.
- **No Cluster client** (OPS-02), and the delete's `SCAN` covers the one node it is connected to.

## Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.cache.lookup-timeout` | `50ms` | What a hung Redis adds to a call. 1 ms to 1 s |
| `llmgw.cache.max-entry-size` | `256KB` | A larger reply is not stored. 1 KB to 1 MB |
| `llmgw.redis.*` | in [rate-limiting](rate-limiting.md) | Shared. `connect-timeout` holds for each of the two connections |
| `llmgw.team-settings.refresh-interval` | `30s` | The lag of a changed lifetime on other replicas |
| `llmgw.auth.hmac-secret` | in [auth-and-teams](auth-and-teams.md) | The key's secret is derived from it |

A value out of bounds stops the start and names the property (`StartupFailureTest`). Constants: 64 waiting writes (`BufferedReplyWrites`); 1 s per write, 30 s and `COUNT 1000` per delete (`RedisResponseCache`); 24 h as the longest lifetime (`CacheTtl` and the `CHECK` of `V5`). None of these numbers has a public source; they are this project's judgment.

## How to extend

- **Leaving a fifth member out of the key** needs both reasons: its provider documents that it does not shape the answer, and clients vary it between equal requests. It goes in `EXCLUDED`, with a new version.
- **CACHE-02** goes after an exact `Miss` and before the provider, with the same entry, storable rules and directives. It needs its own opt-in, since it stores something derived from the prompt.
- **CACHE-04** reads and writes the same entries: `stream` is not in the key. `AnthropicStreamDecoder` also turns an unknown end into `stop`, and has to say so as `endKnown` does.
- **GRD-01:** input rules go before `ChatCompletionService`, so the key is computed after redaction. Output rules must run on a hit, or the policy's version goes in the key.
- **RTE-02:** `offer` takes the call that was answered, and refuses a reply of another provider or model.

## Tests

- `gateway-core`: `CacheKeysTest` (10 000 seeded changes), `CacheKeyCoverageTest`, `CacheKeyGoldenTest`, `StorableReplyTest`, `ResponseCacheTest`, `ChatCompletionServiceTest`, `InMemoryResponseCacheTest`, which runs `ResponseCacheContract` on the fake.
- `gateway-providers`: `CacheKeyUpstreamOracleTest`: over 10 000 pairs for each adapter, equal keys give equal upstream bodies. `StorableAnswersTest`: the end of an answer, through both readers to the offer.
- `gateway-infra`, no Docker: `BufferedReplyWritesTest` on virtual time, `OutageLogTest`, `SpanMappingTest`.
- `gateway-infra`, `integrationTest`: `RedisResponseCacheIntegrationTest` (the same contract on Redis, key name, a 1 MB entry, delete among many keys), `RedisResponseCacheFailureIntegrationTest` (paused, stopped, silent, full, eviction), `RedisCacheBlockHoundIntegrationTest`, `V5MigrationIntegrationTest`.
- `gateway-app`, no Docker: `CacheRouteTest`, `CacheHeadersTest`, `CachedReplyJsonTest`, `CachedReplyGoldenTest`, `AdminCacheRouteTest`, `StartupFailureTest`, `BlockHoundIntegrationTest` (2000 chats, half of them hits), `TraceTreeTest`.
- `gateway-app`, `integrationTest`: `CacheEndToEndTest` (both adapters, two gateways), `CacheOutageIntegrationTest`, `CacheNoLeakIntegrationTest`.
- `InMemoryResponseCacheWiring` puts the fake in every Spring test; `llmgw.test.response-cache`, default `memory`, turns it off.
- Smoke: `tools/smoke/cache.sh`. `GATEWAY2` adds the second gateway, `REDIS_FAULT=1` the outage, `GATEWAY_LOG` the log checks.

## Decisions

- [ADR-027](../../DECISIONS.md#adr-027): the contract. [ADR-008](../../DECISIONS.md#adr-008): Redis, the eviction policy, a connection of its own. [ADR-018](../../DECISIONS.md#adr-018), revision of 2026-12-28: core may ask whether a member is present.
- [CACHE-01 spec](../../specs/CACHE-01-exact-response-cache.md), ADR-CACHE-01-001 to -008: key what is sent, a keyed hash, off by default, standard `Cache-Control`, a hit unchanged, any temperature and only complete answers, a queue that drops, concurrent misses not joined.

## Gotchas

- The mock answers equal requests equally, so equal bodies do not prove a hit. Read `x-gateway-cache` or the mock's request counter.
- A `CacheDirectives.maxAge` of zero is a bypass, not an age limit: the store is not asked.
- `CacheKey.toString` leaves the digest out, so that no log line has it.
- The order of the `Tag` entries in `CacheKeys.kt` is part of the version.
- The writer runs on `Dispatchers.Default`, which BlockHound does not watch ([gotcha](../gotchas/blockhound-does-not-watch-dispatchers-default.md)).
