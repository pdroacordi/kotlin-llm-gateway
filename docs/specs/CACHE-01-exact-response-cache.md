---
id: CACHE-01
title: Exact response cache per team, with TTL, bypass and status headers
status: done   # not-started | in-progress | done | blocked | skipped
needs: [GW-04, FND-02, COST-02, RL-01]
owner: —
updated: 2026-12-29
references:
  - https://github.com/httpwg/http-core/blob/main/draft-ietf-httpbis-cache-latest.xml
  - https://github.com/redis/docs/blob/main/content/develop/reference/eviction/index.md
  - https://github.com/redis/docs/blob/main/content/commands/scan.md
  - https://github.com/redis/lettuce/blob/7.5.2.RELEASE/src/main/java/io/lettuce/core/RedisClient.java
  - https://github.com/openai/openai-python/blob/main/src/openai/types/chat/completion_create_params.py
  - https://developers.openai.com/api/docs/guides/structured-outputs
  - https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/registry/README.md
  - https://github.com/cloudflare/cloudflare-docs/blob/production/src/content/docs/ai-gateway/features/caching.mdx
  - https://github.com/Helicone/helicone/blob/main/docs/features/advanced-usage/caching.mdx
  - https://github.com/BerriAI/litellm/blob/main/litellm/caching/caching.py
  - https://github.com/BerriAI/litellm/blob/main/litellm/caching/caching_handler.py
---

# CACHE-01: Exact response cache per team, with TTL, bypass and status headers

## 1. Context and goal

"The same prompt is paid for again and again" is one of VISION's problems, and its v1 scenario has repeated questions served from the exact cache. Today every repeat is a provider call.

After this item an operator turns the cache on for a team by giving it a lifetime. A chat request equal to an earlier one of that team is then answered from Redis, with no provider call, no ledger row and a cost of 0. The reply says whether it came from the cache and how old it is, and a client can refuse a cached answer per request.

Two rules shape the design. **A false hit is worse than a miss:** a doubt about whether two requests are equal is a miss. And **the cache can only save work:** no failure of it changes a reply, and a write never delays one.

The cache stores replies, which can repeat what a prompt said. So it is off until someone decides otherwise for a team, as VISION asks for logged content. The item proposes ADR-027, the contract that later items build on.

## 2. Scope

### In
- **Core:** the key, what may be stored, the cache directives, `ResponseCachePort`, `ResponseCache`, `Stage.CacheLookup`.
- **Infra:** `RedisResponseCache`, `BufferedReplyWrites`, migration `V5`.
- **App:** request and response headers, the stored format, `PUT .../cache`, `DELETE .../cache/entries`, `llmgw.cache.*`, `maxmemory` in `compose.yaml`.
- **Calls:** `POST /v1/chat/completions` without `stream`.

### Out
- **Streams** (CACHE-04). Until then a request with `stream: true` neither reads nor writes the cache, and its reply has no cache header. The key already leaves `stream` out, so both forms will share entries.
- **Semantic lookup** (CACHE-02).
- **Embeddings.** A reply can be 198 MiB of bytes that the gateway carries unparsed under its own memory budget (GW-05), and a useful cache there works per input, not per request. Neither fits this item's entry. An embedding call is also the cheapest call to repeat. Proposed as its own row.
- **Joining identical concurrent misses** (ADR-CACHE-01-008).
- **Amounts saved** (section 5, Savings). Metrics (OBS-02) export the counts kept here.
- Guardrails (GRD-01), fallback (RTE-02), a breaker for a hung Redis (RL-03), a Cluster client (OPS-02). Section 5 says what each finds ready.

## 3. Acceptance criteria

- [x] For a team with the cache on, a repeated non-stream chat request is answered with no provider call, no ledger row and no token charge, and with `x-gateway-cache: hit`, `age` and `x-gateway-cost-usd: 0`. Its body equals the first one's.
- [x] A change to any member that reaches the provider, known or unknown, at any depth, gives another key. The four members of section 5 do not.
- [x] Equal keys imply equal upstream bodies on both adapters, apart from those four members and the member order at three levels (oracle test).
- [x] A new field on a request type fails a test until someone decides whether the key covers it.
- [x] Two teams that send the same request never share an entry.
- [x] `no-cache`, `no-store`, `max-age` and `x-gateway-cache-ttl` do what section 4 says.
- [x] Errors, truncated, filtered, refused and empty replies, and replies with estimated usage, are never stored.
- [x] A team with the cache off makes no cache call to Redis and gets no cache header.
- [x] Redis stopped, hung, restarted or full, and a corrupt entry, are each a miss with a normal reply. A hung Redis adds at most `lookup-timeout` per call.
- [x] A write never delays a reply, and memory held for waiting writes is bounded.
- [x] Turning the cache off holds at once on that replica and within `refresh-interval` on others. `DELETE .../cache/entries` removes the team's entries and no other team's.
- [x] No prompt or reply text in a Redis key name, log line or span.
- [x] The lookup path passes BlockHound under concurrent load.
- [x] `./gradlew test` passes with no Docker daemon.
- [x] `verify-gates` green (coverage: core ≥ 80%, overall ≥ 70%)
- [x] Smoke scenarios in section 8 pass (`gateway-smoke`), report in `docs/knowledge/runs/`
- [x] Eval: n/a, no threshold or classifier
- [x] Living docs updated (`docs-update`), including the new `systems/caching`

## 4. Contract

### Request headers

Standard `Cache-Control` request directives where one exists, and one `x-gateway-*` header where none does (ADR-004). They matter only when the team has the cache on.

| Header | Effect |
|---|---|
| none | Read, and store the new reply on a miss |
| `cache-control: no-cache` | Do not answer from the cache. The new reply replaces the entry: a refresh. One that may not be stored (section 5) leaves the old entry, which answers the next plain request |
| `cache-control: no-store` | Do not store this reply. A stored one may still answer: HTTP caching says the same |
| `cache-control: no-cache, no-store` | Full bypass |
| `cache-control: max-age=N` | Accept an entry at most N seconds old; else a miss, whose reply is stored. `max-age=0` is `no-cache` |
| `x-gateway-cache-ttl: N` | Store this reply for N seconds, at most the team's lifetime; a larger N is cut to it |

- **Parsing:** names ignore case, and several lines are one list. An unknown directive is ignored, as HTTP requires. That includes `only-if-cached`, so such a request can still reach the provider. A `max-age` that is not a whole number counts as `no-cache`, the direction HTTP recommends for invalid freshness.
- **Bad TTL:** `x-gateway-cache-ttl` that is not one integer from 1 to 86400 is a 400 on every chat request, cache on or off, streams included: `InvalidRequest`, `code` `invalid_request`, `param` null, `The x-gateway-cache-ttl header must be one integer from 1 to 86400.`
- `pragma` is not read. Some HTTP clients send `no-cache` by themselves; `x-gateway-cache: bypass` shows it.

### Response headers

On a 200 to a non-stream chat of a team with the cache on:

| Header | Value |
|---|---|
| `x-gateway-cache` | `hit`: this is a stored reply. `miss`: the cache was asked and had none it could use, an outage included. `bypass`: the cache was not read, by the client's directive or because of the request (below) |
| `age` | On a hit only: whole seconds since the provider answered. The standard `Age` field |

No `x-gateway-cache` means the cache had no part: it is off for the team, the request is a stream, or the reply is an error. CACHE-02 may add a value, so a client treats an unknown one as "not an exact hit".

### What a hit returns

| Part | On a hit |
|---|---|
| Body | The first reply's, unchanged: `id`, `created`, `model`, `usage`, `service_tier`, every extra |
| `x-request-id` | New, as on every reply. It is what identifies the request; `id` names the provider's completion |
| `x-gateway-deployment` | The deployment that gave the stored reply |
| `x-gateway-cost-usd` | `0`: known to be free, which COST-02 tells apart from an absent header, "not known" |
| `x-ratelimit-*` | As on any call: a hit uses one request and no tokens |

`usage` stays because clients read it to size a conversation. A client that adds up `usage` to get its cost counts hits as paid; the cost header is the right source.

### Which requests

| Request | Cache |
|---|---|
| Non-stream chat, any `temperature`, `seed`, `n`, `tools`, `response_format` | Read and stored |
| With the member `web_search_options` | `bypass`, not stored: the answer depends on when it is asked |
| `store: true` | As any other. On a hit the provider stores nothing new, and the `id` names the completion it stored the first time |
| `stream: true` | Not involved until CACHE-04 |
| Embeddings | Not involved |

**Temperature does not matter.** Reasoning models refuse it and most clients leave it out, so "only at 0" would cache almost nothing. A team that turns the cache on asks for the same answer to the same question; a client that samples on purpose sends `no-cache`. A model that searches the web with no request member to show it cannot be told apart: clients of such a model send `no-store`.

**An `image_url` link is keyed as the text it is.** Fetching the image to key its content would put a download on every call. So if the image behind the same URL changes, the old answer is given until the entry expires. A client of such URLs sends `no-cache`, a URL that names the version, or the image as data.

### Admin API

`PUT /admin/v1/teams/{teamId}/cache` sets the lifetime, which is also the switch:

```json
{"ttl_seconds": 3600}
```

- Required. An integer from 1 to 86400 turns the cache on; null turns it off. A missing, mistyped or unknown member is a 400 with `code` `invalid_request` and `param` `ttl_seconds` where it names one.
- 200 with the team; 404 `team_not_found`; 503 `team_store_unavailable`; 405 with `allow: PUT`.
- A team gains the member `"response_cache":{"ttl_seconds":3600}`, null when off.

`DELETE /admin/v1/teams/{teamId}/cache/entries` deletes what is stored for the team, whether the cache is on or off.

- 200 with `{"deleted": 124}`. An unknown team gives `{"deleted": 0}`: the route reads no team, so entries can be deleted with Postgres down. A `teamId` that is not a UUID is a 404, as on the other routes.
- 503 `response_cache_unavailable` when Redis fails or the work takes over 30 s. Part may be deleted; repeating is safe.

**Error row** (new, frozen by ADR-015 once shipped):

| Condition | Variant | Status | `type` | `code` | `message` |
|---|---|---|---|---|---|
| The delete could not reach Redis or finish | `ResponseCacheUnavailable` | 503 | `server_error` | `response_cache_unavailable` | `The gateway cannot reach its response cache. Include the request ID <id> if you report it.` |

No `/v1` reply ever has this row.

## 5. Design

### Pipeline position

```
auth → request limit → body → [GRD-01 input rules] → resolve model → cache lookup → provider → [GRD-01 output rules] → offer to the cache → reply
```

- **After auth and the request limit.** RL-01's filter counts every `/v1` request before the body is read, so a hit uses one request. Tokens are charged from `CallMeter`'s event, and a hit makes none. No code here for either.
- **After model resolution,** because the key holds the resolved model.
- **Inside `ChatCompletionService`,** which gets the request in the form the provider would get it. When GRD-01 redacts, it does so before calling the service, so "the key is computed after redaction" holds by position.

### The key

The rule: **two requests may share a key only if the gateway would send the provider the same request.** The key is computed from the parsed `ChatCall`, not from the client's bytes, so whitespace, escapes and duplicate members are already settled.

HMAC-SHA-256 over an unambiguous encoding of, in this order:

| Part | Form |
|---|---|
| Operation | the text `chat` |
| Team | 16 bytes of its ID |
| Resolved provider and model | text. Not the deployment ID: two deployments of one model give the same answer |
| `messages` | in order: role; content as null, text or parts; the message's extras. `llmgw` included, since Anthropic gets a translation of it |
| Request extras | every member but the excluded four |

Every value carries a type tag, and text and collections carry their length, so `["ab","c"]` and `["a","bc"]` differ. Text goes in as UTF-16 code units: converting to UTF-8 replaces an unpaired surrogate, so two different texts could become one.

**What is normalised, and what is not:**

| Aspect | Rule | Why |
|---|---|---|
| Member order at three levels: request, message, text part | Sorted by name | It carries no meaning there, and the gateway already rewrites it |
| Member order anywhere deeper: `tools`, `response_format`, `tool_calls`, opaque parts | **Kept, so another order is another key** | OpenAI's structured outputs follow the key order of the schema, and a tool's schema is text to the model. Sorting would be a false hit |
| Numbers | The literal the gateway forwards; `1` and `1.0` differ | Inside a schema the literal is text to the model |
| Defaults, `null` against absent | Different keys | A default belongs to the provider and the model, and changes |
| Unicode, whitespace inside text | Untouched | Different tokens |

A client that serialises its request the same way each time gets hits. RFC 8785 (JCS) is not used, for the second and third rows.

**Excluded members.** A member is left out only if its provider documents that it does not shape the answer, and clients are likely to vary it between equal requests:

| Member | Reason |
|---|---|
| `metadata` | Tags on a stored completion; often holds an ID per call |
| `user`, `safety_identifier` | Name the end user for abuse detection |
| `prompt_cache_key` | Steers the provider's own prompt cache, so cost and not content |

`prompt_cache_options`, `service_tier` and `store` meet the first condition but not the second, so they are in the key: that costs nothing. `stream` and `stream_options` are typed fields that shape only the wire form, and are left out.

Leaving out `user` means that two end users of a team who ask the same thing share an answer. The answer depends on nothing else, so it tells the second one nothing about the first, except, through `age`, that somebody asked.

**Unknown and future members.** The encoder walks `extras` and skips names on a list of four. A member nobody has heard of is therefore in the key on the day a client first sends it. One way to lose that remains: promoting a member from `extras` to a typed field (ADR-018) and forgetting the encoder. `CacheKeyCoverageTest` compares the declared fields of `ChatRequest`, `ChatMessage`, `StreamOptions` and the content types with the list the encoder handles, and fails on a new one.

**Version.** `v1` is in the key's name and covers the encoding and the stored format. It is raised by a change to either, or to what an adapter sends or reads for the same `ChatCall`. Replicas of two versions then miss each other's entries, and old ones expire. `CacheKeyGoldenTest` and `CachedReplyGoldenTest` hold one fixed key and one fixed entry, so a change without a new version fails. Changing a provider's `base-url` or `default-max-tokens` is not seen by the key: the operator deletes entries or waits for the TTL.

**Keyed hash.** The key names Redis shows appear in more places than its values: `MONITOR`, `SLOWLOG`, key scans, monitoring tools. With a plain SHA-256, anyone who sees a name can confirm a guessed prompt. The secret is derived from `llmgw.auth.hmac-secret` by one HMAC over the label `llmgw response cache v1`, so there is nothing new to configure and the two uses cannot meet. Another secret means a cold cache, nothing worse.

### What is stored

Offered to the cache only when all of these hold:

| Rule | Keeps out |
|---|---|
| The provider answered with a completion | Every error |
| Every choice ends in `stop` with text, or in `tool_calls` | `length`, which is a cut answer, and on Anthropic also `pause_turn`; `content_filter`; an unknown or missing reason, also when the adapter gives the client `stop` for it (`ProviderResult.Completed.endKnown`); an empty answer; an audio answer, whose ID expires |
| No choice has a `refusal` that is not null | A refusal would be repeated for the whole TTL, when asking again might be answered |
| The provider reported usage | An estimate would be replayed as if it were known |
| The provider and model that answered are those in the key | RTE-02's fallback replies: an outage's lesser answer must not outlive the outage |
| The directives and the team's setting, read again now, allow it | A call in flight when the cache was turned off |
| At most `max-entry-size` | One reply crowding out many |

Tool calls are stored: the reply only asks the client to act, and the action is the client's. The call IDs repeat, in what are separate conversations.

A `refusal` sits in `extras`. ADR-018 lets core measure a member there but not act on it, so ADR-027's text comes with a small revision: core may also ask whether a member is present and not null.

**Entry:** UTF-8 JSON, written and read by `CachedReplyJson` with Jackson's tree model:

```json
{"stored_at":1798416000000,"deployment":"openai","provider":"openai","model":"gpt-x",
 "completion":{"id":"…","created":1,"model":"…","choices":[{"index":0,"content":"…","message_extras":{…},"finish_reason":"stop","extras":{…}}],"extras":{…}},
 "usage":{"input":14,"output":2,"cached":null,"extras":{…},"billing":{…}}}
```

It holds the domain types whole, not the HTTP body: CACHE-04 turns the completion into stream events, GRD-01 can scan it, and `usage` with `billing` is enough to price what a hit saved. **It never holds the prompt.** A member that is missing or mistyped makes the entry unreadable, which is a miss.

### Modules and ports

| Module | Package | Holds |
|---|---|---|
| `gateway-core` | `.gateway.core.cache` | `CacheTtl`, `CacheDirectives`, `CacheKey`, `CacheKeys` (the encoder), `CachedReply`, `NotStored`, `CachedReplyCodec`, `ResponseCachePort`, `ReplyWrites`, `CacheLookup`, `ResponseCache` |
| `gateway-core` | `.gateway.core.chat` | `ChatCompletionService` takes a `ResponseCache`; `ChatOutcome.Replayed`, `Answered.cache` |
| `gateway-core` | `.gateway.core.team` | `Team.cacheTtl`, `TeamStorePort.setCacheTtl`, `loadSettings`; `TeamSettingsBook` |
| `gateway-core` | `.gateway.core.error`, `.trace` | `ResponseCacheUnavailable` and its row, under `StoreOutage` with `CostStoreFailure`; `Stage.CacheLookup` |
| `gateway-core` `testFixtures` | `.gateway.core.cache` | `InMemoryResponseCache`, `ResponseCacheContract` |
| `gateway-infra` | `.gateway.infra.redis` | `RedisResponseCache` |
| `gateway-infra` | `.gateway.infra.cache` | `BufferedReplyWrites` |
| `gateway-app` | `.gateway.app.cache` | `CacheHeaders`, `CachedReplyJson` |
| `gateway-app` | `.gateway.app.admin`, `.config` | the two routes; `CacheProperties`, `CacheConfiguration` |

```kotlin
// gateway-core, .gateway.core.cache

/** 1 s to 24 h. */
@JvmInline value class CacheTtl(val seconds: Int)

/** What the client asked. [maxAge] zero: do not read. [ttl] null: the team's. */
data class CacheDirectives(val maxAge: Duration? = null, val store: Boolean = true, val ttl: CacheTtl? = null)

/** [digest] is the HMAC in hex; it already covers [team]. */
data class CacheKey(val team: TeamId, val digest: String)

data class CachedReply(
    val deployment: Deployment,
    val completion: ChatCompletion,
    val usage: Usage,
    val storedAt: Instant,
)

/** Null for anything that is not an entry of this version. */
interface CachedReplyCodec {
    fun encode(reply: CachedReply): ByteArray
    fun decode(bytes: ByteArray): CachedReply?
}

sealed interface CacheRead {
    class Found(val bytes: ByteArray) : CacheRead
    data object Absent : CacheRead
    /** No answer in time. The call goes on as a miss. */
    data object Unavailable : CacheRead
}

/** Never throws for an outage. */
interface ResponseCachePort {
    suspend fun find(key: CacheKey): CacheRead
    /** False: not known to be stored. */
    suspend fun store(key: CacheKey, bytes: ByteArray, ttl: CacheTtl): Boolean
    suspend fun deleteAll(team: TeamId): StoreResult<Long>
}

fun interface ReplyWrites {
    /** Does not suspend, block or throw. What it cannot take is dropped and counted. */
    fun offer(key: CacheKey, reply: CachedReply, ttl: CacheTtl)
}

/** Where a new reply goes. The key is for [deployment]'s provider and model, and no other's reply may take it. */
data class CacheSlot(val key: CacheKey, val ttl: CacheTtl, val deployment: Deployment)

sealed interface CacheLookup {
    data object Off : CacheLookup
    data class Hit(val reply: CachedReply, val age: Duration) : CacheLookup
    data class Miss(val slot: CacheSlot?) : CacheLookup
    data class Bypassed(val slot: CacheSlot?) : CacheLookup
}

class ResponseCache(
    private val teams: TeamSettingsBook,
    private val keys: CacheKeys,
    private val port: ResponseCachePort,
    private val codec: CachedReplyCodec,
    private val writes: ReplyWrites,
    private val clock: Clock,
) {
    suspend fun lookup(call: ChatCall, directives: CacheDirectives, trace: RequestTrace): CacheLookup
    fun offer(call: ChatCall, lookup: CacheLookup, result: ProviderResult.Completed)
}
```

In `ChatCompletionService.complete`: resolve, look up, and on a `Hit` return `ChatOutcome.Replayed(reply, age)` before the `chat` span and before `CallMeter`. Otherwise the code of COST-02 runs unchanged, and `offer` follows a completed call. `Replayed` is its own variant, so the handler's `when` does not compile until it is written, and a hit has no `CallCost` to invent. `Answered` gains `cache`, the status for the header or null.

The port holds bytes, so the Redis adapter knows nothing of chat. The codec is in the app because the conversion between Jackson and `JsonValue` lives in `gateway-providers` (ADR-018), which `gateway-infra` may not import.

### The team's setting

`V5__team_response_cache.sql`, the item's only migration:

```sql
-- Null: the response cache is off for the team. The range is CacheTtl's.
ALTER TABLE teams
    ADD COLUMN response_cache_ttl_seconds integer,
    ADD CONSTRAINT teams_response_cache_ttl_range CHECK (response_cache_ttl_seconds BETWEEN 1 AND 86400);
```

One column is both switch and lifetime, so "on without a lifetime" cannot exist. There is no gateway-wide default: storing content is decided per team.

The setting reaches the hot path in the snapshot RL-01 built: `TeamSettingsBook`, whose `loadSettings` reads one more column. A second book would mean a fourth load at startup (COST-06).

### Redis

| Key | Type | Value | TTL |
|---|---|---|---|
| `llmgw:cache:v1:{<team id>}:<64 hex>` | string | the entry | `min(x-gateway-cache-ttl, the team's)` less the wait in the queue, set in the same `SET ... EX` |

- **Source of truth:** none. Every entry may vanish at any time.
- **A hit does not extend the TTL.** On a read, an entry older than the team's lifetime now is a miss, so a shortened lifetime holds within `refresh-interval`.
- **Cluster:** the team is the hash tag, as ADR-008 decided, so a team's entries sit on one shard. OPS-02 judges whether that hurts.
- **A connection of its own,** a second `RedisConnection` with the same options and a byte-array codec. Redis answers one connection in order, so on a shared one a 256 KB reply would hold back the limiter's answer. It has its own `RedisClient`, at the price of two more I/O threads: `SilenceWatch` closes the channel it is given by the client's `NettyCustomizer`, and one client would give it both. So the outage and silence state is per connection.
- **`GET`** through `Mono.timeout(lookup-timeout)` and `publishOn(Schedulers.parallel())`, as RL-01 does, for the same reasons.

**Memory.** `deploy/compose.yaml` starts Redis with `--maxmemory 384mb --maxmemory-policy allkeys-lru`, under its 512 MB container limit.

| Policy | Verdict |
|---|---|
| `noeviction` | A full cache makes Redis refuse writes, and RL-01's script is a write: limits would switch off |
| `volatile-ttl` | Evicts what expires soonest: RL-01's buckets, which live 6 minutes at most |
| LFU | A bucket that just appeared has a low count and goes first |
| `volatile-lru` | Would work, since every key has a TTL, but becomes `noeviction` if ever none does |
| **`allkeys-lru`** | A bucket is touched by every call of its team, so an active one is among the last to go |

Redis's LRU clock counts seconds, so it tells a bucket in use from an entry only while the cache takes longer than that to turn over all of `maxmemory`: here, below about 49 000 misses/s of 8 KB. Otherwise a bucket goes only if the cache turns over all of `maxmemory` while its team is quiet. At 8 KB an entry and 330 misses/s that is about 2 minutes, and the cost is one extra burst (RL-01, failure model). An operator who cannot accept that, or whose Redis is managed with `noeviction`, must size or change it; the systems entry says so. One team can also push out another's entries, which costs hits, never correctness.

### Writing

`offer` runs on the request path, before the reply is written, so a client that leaves then does not lose the entry. It checks the rules of "What is stored", gives the reply to `BufferedReplyWrites` and returns.

1. `BufferedReplyWrites` counts the characters of the reply, stopping at `max-entry-size`, and drops a larger one. This is before the queue, so the queue is bounded in bytes.
2. A `Channel` of 64 takes it with `trySend`. Full: dropped and counted.
3. One coroutine encodes, checks the size in bytes, asks the team's setting again (off: dropped; shorter: the shorter one), takes the whole seconds the reply waited from its lifetime (none left: dropped), and sends `SET`, for at most 1 s, a deadline `RedisResponseCache` keeps so that it notices the silence. A failure is counted and dropped. After a timeout Redis may still have applied the `SET`, so no count or line says "lost". No retry: the next miss writes it.
4. `close()` drops what waits. A cache entry is not worth shutdown time.

Memory: 64 x 256 KB, so about 16 MB of text and perhaps twice that in the heap, an estimate.

### Deleting a team's data

- **By itself:** every entry goes at its TTL, at most 24 hours.
- **At once:** the operator calls `DELETE .../cache/entries`. It runs `SCAN` with `MATCH llmgw:cache:*:{<team id>}:*` and `COUNT 1000`, and `UNLINK`s what it finds, all versions included. `SCAN` returns every key present from start to end, at the price of walking all of Redis in small steps, on an operator's rare request.
- **For good:** turn the cache off, wait `refresh-interval` and a second more, then delete. Repeating is safe. A replica that cannot read Postgres keeps its old settings and goes on storing: wait for it to recover, then delete again until the count is 0. What the order is for:
  - with the cache on, a call under way during the delete stores its reply after it;
  - turned off, this replica stores nothing more: `offer` and the writer each ask the setting again. A `SET` already sent can still arrive, for which the second is; on one connection Redis runs it before a later delete;
  - another replica stores until its next refresh.
- **A client** keeps a reply out with `no-store`. A team has no route of its own: `/admin` is the operator's (ADR-022).
- Revoking a key deletes nothing: entries belong to the team.

Entries are not encrypted by the gateway. Redis is inside the trust boundary, like Postgres; the network and disk around it are the operator's, and `rediss://` is supported (RL-01). The dev stack writes nothing to disk.

### Savings

A hit has no ledger row (ADR-025: a row is a provider call). What it saved is not recorded: the amount is what a call would have cost, so it is not a cost, and nobody asks for it yet. `ResponseCache.stats()` counts hits, and the entry keeps what is needed to price one later. If COST-03's report should show savings, COST-03 gives them their own store.

### The seams

| Item | Finds |
|---|---|
| CACHE-04 | The same `CacheKeys` and `CachedReply`. In `stream`, a lookup before `port.stream`, and a hit emitted as `Started`, chunks, `Completed`. It decides whether a finished stream is stored, and sets the header at the commit |
| CACHE-02 | A place after an exact `Miss` and before the provider; a new `CacheLookup` variant; the same entry format, storable rules, directives and setting. It must decide its own opt-in, since it stores something derived from the prompt |
| GRD-01 | Input rules before the service. For output rules it must choose: run them on a hit too, or put the policy's version in the key. Otherwise a rule made stricter would not apply to stored replies |
| RTE-01 | The key follows the resolved model, so a changed alias misses by itself |
| RTE-02 | The rule that the answering model must be the key's. A hit needs no healthy provider |

### Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant S as ChatCompletionService
    participant K as ResponseCache
    participant R as Redis
    participant P as Provider
    participant W as BufferedReplyWrites
    C->>S: authenticated, admitted, parsed
    S->>S: resolve the model
    S->>K: lookup(call, directives)
    K->>R: GET, at most 50 ms
    alt entry, readable and young enough
        R-->>K: bytes
        K-->>S: Hit
        S-->>C: stored body, x-gateway-cache: hit, age, cost 0
    else nothing, no answer, or unreadable
        K-->>S: Miss
        S->>P: complete
        P-->>S: completion, usage
        S->>W: offer, if it may be stored
        S-->>C: reply, x-gateway-cache: miss
        W->>R: SET ... EX
    end
```

`docs/diagrams/sequence-chat-completion.md` and the teams ER diagram are updated in step 8.

### Failure model

**An outage is a miss.** No case below changes a status or a body.

| Situation | Client | State |
|---|---|---|
| Redis refuses connections | A normal reply, `miss`, no wait | The write is dropped and counted |
| Redis hangs | As above, after at most `lookup-timeout` (50 ms), on top of RL-01's 100 ms if the team has limits | RL-03 adds a breaker |
| Redis restarts | `miss` until entries return | Empty; no persistence |
| Redis full | Nothing | `allkeys-lru` evicts. Under `noeviction` the write is refused and counted |
| Entry corrupt or cut | `miss`; the new reply replaces it | Counted as `corrupt`, WARN |
| Entry of an older version | `miss` | Another key name, never read; expires |
| Clocks of two replicas differ | `age` is off by the difference, never negative | `max-age` is as exact as the clocks |
| Client leaves during the lookup | | The lookup is cancelled and the provider is not called |
| Client leaves during the provider call | | Cancelled as today; nothing is stored |
| Client leaves during the reply | | The entry is stored |
| Provider down | A hit is served; a miss gets GW-01's error | |
| Postgres down | The last setting holds, for cached keys | `PUT` gives 503; the delete works |
| Identical requests at the same time | Each reaches the provider; the last to finish is kept | ADR-CACHE-01-008 |
| A bug in the encoder | 500, as any bug before the call | Property tests and the golden test stand against it |
| Process killed | | Waiting writes are lost |
| Broker | n/a | |

- **Timeouts:** 50 ms for a lookup. 256 KB takes about 2 ms at 1 Gbit/s; the rest is room for a pause. 1 s for a write, off the path.
- **Retries:** none. **Idempotency:** a write replaces the entry, so doing it twice changes nothing.

### Observability

- **Span:** `cache_lookup`, INTERNAL, child of the server span, by the recipe in [observability](../knowledge/systems/observability.md): `Stage.CacheLookup`, a field `StageResult.cache`, the mapping branches and a line in `OtelTracing.rehearse`. Only when Redis is asked, so neither for a team with the cache off nor on a bypass.

  | Attribute | Value |
  |---|---|
  | `llmgw.cache.outcome` | `hit`, `miss`, `expired` (older than `max-age` or the team's lifetime), `corrupt`, `unavailable` |
  | `llmgw.cache.age` | seconds, on a hit |
  | `llmgw.cancelled` | as on the other stages |

  The status is unset for every outcome, because the call goes on; it is Error only when the stage itself throws. The header folds the last four into `miss`; the span tells them apart.
- **A hit has no `chat` span.** That span is the provider call, and its tokens are summed by whoever reads it.
- **`gen_ai.response.cached`** exists only on the conventions' `main`: a changelog fragment not yet released, and v0.1.0 is the only release. ADR-OBS-01-006 pins that release, so the attribute is ours, `llmgw.cache.outcome`. When the pin moves, a hit adds `gen_ai.response.cached: true`. The guidance there matches this design: true only on a full hit, never false, and no token attributes beside it.
- **Counters:** `ResponseCache.stats()`: lookups by outcome, bypasses, and replies not stored by reason. `BufferedReplyWrites.stats()`: stored, and dropped by `too_large`, `buffer_full`, `turned_off`, `expired`, `failed` (not confirmed), `shutdown`. OBS-02 exports them.
- **Logs:** WARN `Response cache not answering: cause={} lookups={} writesNotConfirmed={}` at most once a minute, and INFO on recovery from an outage it warned about, which after a failed `SET` takes a `SET` that worked; a success does not reset the minute. WARN `Unreadable cache entries: count={}`, at most once a minute. WARN `Team cache not fully deleted: team={} deleted={} cause={}`, one for each failed call of the operator. INFO `Team cache set: team={} ttlSeconds={}` and `Team cache entries deleted: team={} deleted={}`.
- **Logs of a bug, at ERROR:** `Response cache not answering because of a bug: cause={}`, `Replies not cached because of a bug: cause={} replies={}` and `Replies are not cached until a restart: the writer stopped`.
- **Never recorded:** prompt or reply text, key digests, an entry's bytes, a Redis error's text.

### Configuration

| Property | Default | Note |
|---|---|---|
| `llmgw.cache.lookup-timeout` | `50ms` | What a hung Redis adds to a call. 1 ms to 1 s |
| `llmgw.cache.max-entry-size` | `256KB` | 1 KB to 1 MB. A larger reply is not stored |
| `llmgw.team-settings.refresh-interval` | `30s` | RL-01's property. The lag of a changed setting on other replicas |
| `llmgw.redis.connect-timeout` | `2s` | RL-01's property. The start waits at most this long for each of the two connections |

Constants: 64 waiting writes, 1 s per write, 30 s and `COUNT 1000` for a delete, 24 h as the longest lifetime. None of these numbers has a public source; they are this project's judgment. The gateway still starts and serves without Redis.

## 6. Reuse

- Patterns: [typed-core-with-json-extras](../knowledge/patterns/typed-core-with-json-extras.md), [catalog-snapshot-for-a-non-suspending-read](../knowledge/patterns/catalog-snapshot-for-a-non-suspending-read.md), [port-fake-proved-by-a-shared-contract-test](../knowledge/patterns/port-fake-proved-by-a-shared-contract-test.md), [explicit-trace-with-typed-stage-facts](../knowledge/patterns/explicit-trace-with-typed-stage-facts.md), [one-error-funnel](../knowledge/patterns/one-error-funnel.md).
- Code: `KeyHasher`'s cloned `Mac`, RL-01's `RedisConnection`, `SnapshotRefresher` and outage log, the shape of COST-02's `BufferedUsageSink`, `exactTreeReader`, `readTreeOrNull`, `toJsonValue`, `ChatResponseWriter`, `AdminMembers`, `isolatedGateway()`, `team-key.sh`, `seed-prices.sh`.
- Gotchas: [json-number-literals-normalise-through-big-decimal](../knowledge/gotchas/json-number-literals-normalise-through-big-decimal.md), [blockhound-does-not-watch-dispatchers-default](../knowledge/gotchas/blockhound-does-not-watch-dispatchers-default.md), [spring-jackson-encoder-logs-the-value-at-debug](../knowledge/gotchas/spring-jackson-encoder-logs-the-value-at-debug.md), [integration-test-suite-has-no-test-resources](../knowledge/gotchas/integration-test-suite-has-no-test-resources.md).
- Bugs: [team-store-timeout](../knowledge/bugs/team-store-timeout-resumes-on-default-executor.md), [reporting-span-exporter-logs-every-flap](../knowledge/bugs/reporting-span-exporter-logs-every-flap-of-the-collector.md), [tests that pass without the behaviour](../knowledge/bugs/gw-04-tests-pass-without-the-behaviour-they-name.md).
- ADRs: ADR-004, -005, -006, -008, -015, -016, -018, -020, -021, -022, -023, -025, -026, and ADR-027, proposed with this spec.

## 7. Execution plan

Eight steps, one commit's worth each, after RL-01 is committed. TDD: the named tests first, each seen red. Every step ends with `./gradlew test` green and no Docker.

- [x] **Step 1: the key (core).** `CacheTtl`, `CacheKey`, `CacheKeys`, the excluded and uncacheable names.
  Tests: `CacheKeysTest`, `CacheKeyCoverageTest`, `CacheKeyGoldenTest`; in `gateway-providers`, `CacheKeyUpstreamOracleTest`.
- [x] **Step 2: the policy (core).** `CacheDirectives`, `CachedReply`, what may be stored, the ports, `InMemoryResponseCache`, `ResponseCache`, `Stage.CacheLookup`.
  Tests: `StorableReplyTest`, `ResponseCacheTest`, `InMemoryResponseCacheTest`.
- [x] **Step 3: the setting.** `V5`, `Team.cacheTtl`, `setCacheTtl`, `loadSettings`, the `PUT` route.
  Tests: `TeamStoreContract` cases, `V5MigrationIntegrationTest`, `AdminCacheRouteTest`.
- [x] **Step 4: Redis (infra).** Start with U1 and U2. `RedisConnection` takes a codec; `RedisResponseCache`; `maxmemory` in `compose.yaml`.
  Tests: `RedisResponseCacheIntegrationTest`, `RedisResponseCacheFailureIntegrationTest`, `RedisCacheBlockHoundIntegrationTest`.
- [x] **Step 5: the format and the writer.** `CachedReplyJson`, `BufferedReplyWrites`.
  Tests: `CachedReplyJsonTest`, `CachedReplyGoldenTest`, `BufferedReplyWritesTest`.
- [x] **Step 6: the service, the headers and the wiring.** `Replayed`, `CacheHeaders`, `CacheProperties`, `CacheConfiguration`, `InMemoryResponseCacheWiring` in both app test source sets, in one commit.
  Tests: `ChatCompletionServiceTest`, `CacheHeadersTest`, `CacheRouteTest`, `StartupFailureTest` cases, `BlockHoundIntegrationTest`.
- [x] **Step 7: delete, span, end to end, outage.** `DELETE .../cache/entries`, `ResponseCacheUnavailable`, the mapping.
  Tests: `ErrorReplyTest`, `AdminCacheRouteTest`, `SpanMappingTest`, `TraceTreeTest`, `CacheEndToEndTest`, `CacheOutageIntegrationTest`, `CacheNoLeakIntegrationTest`.
- [x] **Step 8: smoke and docs.** `tools/smoke/cache.sh` and the run. `systems/caching`, with "turning it on", "deleting a team's data" and "sizing Redis"; ADR-027 and the lines on ADR-008 and ADR-018 in `DECISIONS.md`; CLAUDE.md's row and module list; the rate-limiting, observability, auth-and-teams, provider-adapters and local-stack entries; diagrams; glossary (`CacheOutcome.EXACT_HIT` becomes `CacheLookup.Hit`; cache directive, cache entry added); a pattern entry `cache-key-from-what-is-sent` with its INDEX line; roadmap rows.

## 8. Tests

**Core unit (TDD):**
- `CacheKeysTest`, over a seeded generator of requests (nested extras, every content form, unknown members, `llmgw`), 10 000 cases, the seed printed on failure:
  - **any change, another key:** each generated request is changed once, at a place chosen among all of its values: a text by one character, a number's literal, a boolean, `null` against absent, a member added, removed or renamed, an array's items swapped, a member moved one level, two members of a nested object swapped. Every change gives another key;
  - **no change, same key:** a rebuilt equal request, and one with members shuffled at the three sorted levels;
  - each excluded member, added or changed, gives the same key; the same name one level deeper gives another;
  - boundaries by name: `["ab","c"]` and `["a","bc"]`; `"1"`, `1` and `1.0`; `{}` , `[]`, `""` and `null`; two different unpaired surrogates; text moved between two messages;
  - another team, provider or model gives another key; another deployment ID does not.
- `CacheKeyCoverageTest`: declared fields against the handled list. Planted once by hand: a new field on `ChatRequest` must fail it.
- `StorableReplyTest`: one case per rule of "What is stored"; `n` of 2 with one cut choice; `refusal` null, absent and a text.
- `ResponseCacheTest`, on the fake with a fixed clock: cache off asks nothing; hit, miss, expired by `max-age`, by a shortened lifetime; an age never negative; each directive alone and both together; the TTL is the smaller of the two; `web_search_options` bypasses; `Unavailable` and unreadable bytes are misses with a slot; turned off during the call, nothing is offered; another model answered, nothing is offered.
- `ChatCompletionServiceTest`: a hit calls neither the port nor the meter and opens no `chat` span; a cancelled lookup calls no provider; a miss makes COST-02's one event.
- `ResponseCacheContract`: store then find; another team's key finds nothing; overwrite; expiry; `deleteAll` counts, spares other teams, and works on an empty cache.

**`gateway-providers`, `src/test`:** `CacheKeyUpstreamOracleTest`: for 10 000 generated pairs, equal keys imply equal bodies from `OpenAiRequestWriter` and `AnthropicRequestWriter`, once the four members, what Anthropic derives from them, and the order at the three levels are taken out. This is the test of the rule itself, not of the encoder's idea of it.

**`gateway-infra`, `src/test`:** `BufferedReplyWritesTest`, on virtual time: a write is made at once; a full queue drops and counts while `offer` returns at once; an oversized reply never enters the queue; a hung port costs 1 s per write and never a caller; a team turned off while its reply waits is not written; `close()` returns at once and counts; `offered = stored + dropped + waiting`.

**`gateway-app`, `src/test`,** on the fakes:
- `CacheRouteTest`: miss then hit, bodies byte-equal, provider called once; the headers of section 4, cost `0` included; a stream and an embedding have no cache header and store nothing; 400 for each bad TTL, on a stream too; errors have no cache header; two keys of a team share an entry, **two teams with the same request do not**; a hit takes one request and no tokens, and leaves no ledger row.
- `CacheHeadersTest`: case, spaces, several lines, quoted values, unknown directives, `max-age` of -1, 1.5, text and more than a `Long`.
- `CachedReplyJsonTest`: a round trip of generated replies is equal, number literals included; every prefix of an entry, a missing or mistyped member and random bytes give null and never throw.
- `AdminCacheRouteTest`: each 400, 404, 405 and 503; off and on; the delete with the team store down.
- `BlockHoundIntegrationTest`: 2000 chats with the cache on, half of them hits.

**Integration (Testcontainers):**
- `RedisResponseCacheIntegrationTest : ResponseCacheContract`; the key's exact name; `PTTL` after `SET`; a 1 MB entry; `deleteAll` among 20 000 keys of other teams and an RL-01 bucket, which stays.
- `RedisResponseCacheFailureIntegrationTest`, a private container: paused, `Unavailable` within the timeout plus a margin; stopped, at once; restarted, found again after a store. With `maxmemory` small and `noeviction`, `store` is false; with `allkeys-lru`, a bucket touched throughout survives five times `maxmemory` of entries, at 3 s for each.
- `RedisCacheBlockHoundIntegrationTest`: 32 callers on a parallel scheduler of 32 threads, 20 000 finds and stores of mixed sizes. Planted by hand once: a `Thread.sleep` must fail it.
- `V5MigrationIntegrationTest`: applied versions are exactly 1 to 5; a team from before has null; the `CHECK` refuses 0 and 86401.
- `CacheEndToEndTest`: both adapters through the mock, tool calls and `llmgw.thinking_blocks` included; hit on a second gateway through `isolatedGateway()`; off on one, off on the other within the interval.
- `CacheOutageIntegrationTest`: starts with Redis down and serves; paused mid-run, every call is a 200; one WARN and one INFO.
- `CacheNoLeakIntegrationTest`: canary text of a prompt and a reply appears in no key name, log line or exported span, and the prompt's in no value.

**Smoke scenarios (`gateway-smoke`),** `tools/smoke/cache.sh`, with `gateway-app` on `local`, the mock, and compose Postgres and Redis. Each run creates its own teams. "No provider call" is read from the mock's request journal, never inferred from the text, because the mock answers equal requests equally.

1. A team with the cache off: two equal chats, two provider calls, no `x-gateway-cache`, no key in Redis.
2. `PUT` with 60 s; the same chat twice: `miss`, then `hit` with `age`, equal bodies, new `x-request-id`, one provider call.
3. The hit has `x-gateway-cost-usd: 0`, no ledger row by its `x-request-id`, and `x-ratelimit-remaining-requests` one lower with tokens unchanged.
4. The request with its members in another order: `hit`. With `metadata` and `user` changed: `hit`.
5. One change each: `temperature`, `seed`, a tool's description, the order of two schema properties, an unknown member: five misses.
6. A second team sends the same chat: `miss`, and a provider call.
7. `no-cache` after the mock is given a new answer: `bypass` with the new answer, then a plain request: `hit` with the new answer.
8. `no-store` on a new request: `miss`; again: `miss`. `no-cache, no-store` on a stored one: `bypass`, and the stored one still answers.
9. `max-age=1` after 2 s: `miss`. `x-gateway-cache-ttl: 1`, then 2 s: `miss`. A TTL of 0: 400.
10. Mock answers with `length`, `content_filter`, no usage, and a 429: none is stored.
11. `web_search_options`: `bypass`. A stream twice: two provider calls, no cache header.
12. The Anthropic path: `miss`, `hit`, bodies equal.
13. A corrupted entry, written over with `redis-cli`: `miss` with a normal reply, one WARN, then `hit`.
14. `DELETE .../cache/entries` for one team: its count, then `miss`; the other team still gets `hit`. `PUT` null: no header.
15. Two gateways: stored through one, `hit` on the other.
16. `CONFIG GET` shows `allkeys-lru` and 384 MB.
17. `REDIS_FAULT=1`: stopped, 50 chats are 200 with `miss` in their usual time; paused, each takes at most 150 ms more; started again, hits return; no ERROR; the stack restored as found.
18. No canary text in the log or in any key name.
19. The existing scripts pass. Reported: p50 of a hit, and p50 added by a miss against the last baseline.

**Eval (`ai-eval`):** n/a, no threshold, classifier or routing policy.

**Claims not yet run or read:**

| # | Claim | Basis | Settled by |
|---|---|---|---|
| U1 | One `RedisClient` gives two connections with different codecs and separate channels | `connectAsync(codec, uri)` creates an endpoint and a channel per call; read through a summary of the source | Settled, and not used: `NettyCustomizer` belongs to the client's resources, so with one client `SilenceWatch` could not tell the channels apart. Each connection has a client. `RedisResponseCacheIntegrationTest` sees two connections in `CLIENT LIST` |
| U2 | `RedisConnection` can take a codec with no change for the limiter | RL-01's spec; its code does not exist yet | Not so: `RedisConnection`, `RateLimitScript` and `OutageLog` changed in form to be shared. The limiter's behaviour did not, and its tests pass with only construction changed |
| U3 | OpenAI's structured outputs follow the schema's key order | Its guide could not be opened from here; seen as quotations in a search summary, where one user reports exceptions. If it is wrong, keeping order costs only misses | Still open; not needed |
| U4 | Member order in the request, a message and a text part does not change an answer | This project's reading of a JSON API with named members; no vendor statement found | Still open; the oracle test treats the three orders as equal by definition |
| U5 | `metadata`, `user`, `safety_identifier` and `prompt_cache_key` do not shape an answer | openai-python's docstrings, read as a summary | Accepted, not tested against a provider |
| U6 | The key costs tens of microseconds for a common request, and 10 to 20 ms on the event loop for a 10 MB body, less than parsing it | Estimate from common HMAC-SHA-256 rates | Timed on a 2.3 GHz Xeon with SHA extensions, medians: 8 µs for 2 000 characters, 0.33 ms for 100 000, 3.3 ms for 1 million, 33 ms for 10 million. Below 5 ms at 1 MB, so no request bypasses for its size; at 10 MB it is above the estimate |
| U7 | Hashing, encoding and decoding take no lock BlockHound reports | `KeyHasher` clones a `Mac` today; `warmUp()` covers Jackson's first use | Holds: `BlockHoundIntegrationTest` (2000 chats, half hits) and `RedisCacheBlockHoundIntegrationTest`, each seen red with a planted `Thread.sleep` |
| U8 | An active bucket survives a cache under eviction | Redis's LRU is a sample, not exact | Holds at a pace: the bucket survived five turnovers of 10 MB at 3 s each. With the memory turned over in under a second or so it was evicted, since the LRU clock counts seconds (section 5, Memory) |
| U9 | `gen_ai.response.cached` is in no release | A local clone's changelog fragment, and a releases page that lists only v0.1.0, both read today | Holds: on 2026-12-29 the only tag is v0.1.0, whose registry page lacks the attribute; `main` has it |
| U10 | Cloudflare's gateway caches only when turned on, hashes provider, model and the whole body, and does not join concurrent requests; Helicone uses `Cache-Control`; LiteLLM leaves unknown members out of the key unless told otherwise | Their docs or source, read as summaries today | Prior art only; not checked again |
| U11 | Nothing in this spec has been compiled or run | Plan only | Steps 1 to 7 are built and tested. The smoke script is written and has not run |

Not opened: rfc-editor.org (the HTTP caching text was read from the working group's repository, where it is the current draft of RFC 9111; RFC 8785 is described from general knowledge), developers.openai.com, Portkey's documentation.

## 9. Success metrics

| Metric | Target | Measured by |
|---|---|---|
| False hits | 0 in 10 000 generated changes and 10 000 oracle pairs | `CacheKeysTest`, `CacheKeyUpstreamOracleTest` |
| Provider calls for a repeated request inside the TTL | 0 | smoke 2, 12 and 15 |
| Gateway time of a hit | p50 below 5 ms locally | smoke 19 |
| Latency added to a miss | one Redis round trip: below 1 ms at p50 locally | smoke 19; OPS-01 for p99 |
| Latency added for a team with the cache off | inside the noise | smoke 19 |
| Added time per call, Redis stopped / hung | 0 / at most 50 ms | smoke 17 |
| Hit rate | reported, no target: it depends on the traffic | OBS-02 |

## 10. ADRs (local)

What other items rely on is proposed for `DECISIONS.md` as ADR-027. These are the choices behind it. All are dated 2026-12-28.

### ADR-CACHE-01-001: Key what is sent, and sort only where order means nothing
- **Context:** ADR-018 lets any member through, and OpenAI's request grows. A false hit gives a wrong answer with no sign of it.
- **Options considered:**
  - A) A list of members that count. LiteLLM works this way unless configured. Rejected: a member nobody listed is a false hit.
  - B) A hash of the raw body, as Cloudflare documents. Safe, but whitespace and a per-call `metadata` make misses, and it would skip GRD-02's redaction.
  - C) Full canonical JSON (RFC 8785): sorted members at every depth, numbers as doubles. Rejected: the order of a schema's properties can change the output, and doubles merge different literals.
  - D) Everything in the parsed request but a short list, sorted at three levels, verbatim below.
- **Decision:** D, with a coverage test for typed fields and an oracle test against both request writers.
- **Consequences:** A client whose serialiser reorders nested members gets misses. A fifth exclusion needs the two reasons of section 5. Buys: a new member is safe with no code.

### ADR-CACHE-01-002: A keyed hash, with a derived secret
- **Options considered:** A) SHA-256: a key name confirms a guessed prompt. B) HMAC with a new secret: one more value to configure and lose. C) HMAC with a secret derived from the one the gateway has.
- **Decision:** C.
- **Consequences:** Replicas must share the HMAC secret, as auth already requires. GW-12's rotation empties the cache. It does not protect values: who reads those has the replies. Buys: key names carry nothing.

### ADR-CACHE-01-003: Off until a team is given a lifetime
- **Context:** Replies at rest are content, and VISION keeps content only by a team's choice.
- **Options considered:** A) On for everyone, opt out: personal data in Redis that nobody chose. B) Opt in per request by header: no migration, but every client must change, and any holder of a key decides. C) A gateway-wide default as well: a team could then not be told apart from one that chose. D) One nullable lifetime per team.
- **Decision:** D. A request can only tighten it.
- **Consequences:** One migration and one route. Buys: "drop-in" for the team's clients, and one place that says whose content is stored.

### ADR-CACHE-01-004: Standard `Cache-Control` for reading, one header of ours for the TTL
- **Options considered:** A) Only `x-gateway-*` headers: two names for what HTTP already defines. B) `Cache-Control` with `max-age` as the TTL to store, as Helicone does: it reverses the directive's meaning in a request, an age limit. C) The standard directives in their standard meaning, and `x-gateway-cache-ttl` for what HTTP has no request directive for.
- **Decision:** C, with `x-gateway-cache` and the standard `age` on the reply.
- **Consequences:** `no-store` alone can still be answered from the cache, which surprises some; the full bypass is both directives. Buys: a contract that is already documented elsewhere.

### ADR-CACHE-01-005: A hit is the stored reply, unchanged
- **Options considered:** A) A new `id` and `created`: the `id` would name nothing at the provider. B) `usage` set to 0: honest for cost, but clients size their context from it. C) The stored body as it is, and the difference in headers.
- **Decision:** C.
- **Consequences:** `id` is not unique per request; `x-request-id` is. Buys: a hit cannot differ from a miss in anything a client parses.

### ADR-CACHE-01-006: Cache at any temperature, and store only complete answers
- **Options considered:** For requests: A) only `temperature` 0 or a `seed`: almost nothing would qualify, and neither guarantees equal output. B) all, with a way out per request. For replies: C) every 200. D) only complete, unrefused answers with reported usage.
- **Decision:** B and D.
- **Consequences:** Repeated sampling needs `no-cache`. A provider that never reports usage is never cached, which `stats()` shows. Buys: a bad reply lives for one request, not for a TTL.

### ADR-CACHE-01-007: Writes go through a small queue that drops
- **Options considered:** A) Write before replying: adds a round trip, or a timeout in an outage. B) Launch a coroutine per write: unbounded memory while Redis hangs. C) COST-02's sink, which retries: an entry is worth less than an event. D) A queue of 64, bounded in bytes, that drops and counts.
- **Decision:** D.
- **Consequences:** A burst can leave replies unstored. The next request may arrive before the write, and misses. Buys: nothing on the reply's path, and a fixed bound on memory.

### ADR-CACHE-01-008: Identical concurrent misses are not joined
- **Context:** N equal requests that arrive before the first ends make N provider calls.
- **Options considered:** A) One call per replica that the others wait for: its cancellation, its failure and its deadline would become theirs, and its cost belongs to one request ID. B) A lock in Redis: the same across replicas, plus waiting on a holder that died. C) Let each call.
- **Decision:** C. Cloudflare documents the same behaviour for its gateway.
- **Consequences:** A burst on a cold key is paid in full once. Nobody has measured how common that is here; the miss counts of OBS-02 can bring it back. Buys: one request's failure stays its own.

## 11. Log

Append-only, newest at the bottom.

### 2026-12-28: Plan
- **Who:** gateway-architect
- **Done:** this spec. ADR-027, the lines for ADR-008 and ADR-018, and the roadmap rows were drafted outside the tree, because COST-02 is being built in it.
- **Decisions:** ADR-CACHE-01-001 to -008. COST-02 and RL-01 are taken as built, from their specs. Read today, mostly as summaries: the HTTP caching draft, Redis's eviction and `SCAN` pages, Lettuce's `RedisClient`, openai-python's request types, the caching pages of Cloudflare and Helicone, LiteLLM's cache source; read directly: the GenAI registry on `main`.
- **Next:** RL-01 committed, then step 1.

### 2026-12-29: Implementation started
- **Who:** orchestrator
- **Done:** ADR-027, the lines on ADR-008 and ADR-018 and the roadmap rows are in the tree. RL-01 is committed.
- **Decisions:** RL-01 already named `TeamSettingsBook`, `loadSettings` and `llmgw.team-settings.*`, so step 3 has no rename. RL-01 also built `Outcome` and `SilenceWatch`, which the cache's connection needs for the same reasons.
- **Next:** step 1.

### 2026-12-29: Steps 1 to 7
- **Who:** implementation subagent
- **Done:** steps 1 to 7, and `tools/smoke/cache.sh`, which has not run.
- **Decisions**, where the build differs from the plan; the sections above say what was built:
  - Two `RedisClient`s and not one (U1).
  - `CacheSlot` holds the deployment, because the model a completion names can be a dated form of the one in the key.
  - `unstorable()` gives the reason, which `stats()` counts, in place of a yes or no.
  - The writer has a fifth reason to drop, `turned_off`, and stores with the shorter of the two lifetimes if the team's changed while a reply waited.
  - The write's deadline is the Redis adapter's, not the writer's.
  - Lines and counts say "not confirmed" for a write that timed out.
  - `offer` runs after the `chat` span and the usage event, so a bug in the cache cannot record a call twice.
- **Found:**
  - A `user` or `safety_identifier` that is not a string gets a 400 from the Anthropic adapter. The key leaves both out, so such a request can get a hit instead of the 400. The answer is the right one for the rest of the request, so it stays.
  - A bucket in use can be evicted when the cache turns over all of Redis's memory within about a second (U8).
- **Not verified:** the smoke scenarios, latency over a real network, a Redis Cluster.
- **Next:** the review, the smoke run, step 8.

### 2026-12-29: Review fixes
- **Who:** implementation subagent
- **Done:** the seven findings of the review. The four with an entry are fixed: [1](../knowledge/bugs/cache-stores-an-anthropic-answer-whose-end-is-unknown.md), [2](../knowledge/bugs/trace-tree-test-counts-the-setup-requests-server-span.md), [3](../knowledge/bugs/cache-log-says-answering-again-while-writes-are-refused.md), [4](../knowledge/bugs/cached-reply-lifetime-starts-after-the-queue.md). 5 and 7 are text, in sections 4 and 5. 6 is two tests that the 30 s hold for the whole delete. Each test was seen red.
- **Decisions:**
  - The client still gets `stop` for an end the Anthropic adapter does not know. `ProviderResult.Completed.endKnown` tells core.
  - The writer measures the wait from the offer on its own `TimeSource`, not from `storedAt`: the two are the same moment, and a clock step cannot change it. It takes whole seconds, since a lifetime of 1 s would otherwise never be stored. So an entry can outlive its lifetime by less than a second, and `age` never says more than the lifetime.
  - An outage of writes outlasts one of reads: a read that fails during it does not let a read end it. The limiter reports as before.
- **Next:** the smoke run.

### 2026-12-29: Smoke and docs
- **Who:** tester, docs subagent and orchestrator
- **Done:** the run, [2026-12-29-smoke-cache](../knowledge/runs/2026-12-29-smoke-cache.md), on two gateways: `cache.sh` 79 PASS with `REDIS_FAULT=1`, and the older scripts without a regression. [systems/caching](../knowledge/systems/caching.md) and the rest of step 8.
- **Measured:** a miss adds 0.36 to 0.44 ms at p50 (target below 1 ms); a hit takes 0.57 to 0.64 ms. In 8 outages under traffic, 44,989 of 44,989 calls returned 200. A hung Redis adds about 150 ms a call, limiter and cache together, for about 5 s.
- **Changed:** `cache.sh` only: the mock is reset before scenario 10, and its header asks for a minute between runs.
- **Left open:** scenario 17 hangs Redis for less than the 5 s after which the connection is dropped, so the script does not cover the drop; it was run by hand (FND-10). A delete on a hung Redis with no other traffic waits its full 30 s before the 503.
- **Not verified:** eviction in a full Redis over HTTP, memory of a full write queue, a remote or TLS Redis, Redis Cluster, a real provider.
