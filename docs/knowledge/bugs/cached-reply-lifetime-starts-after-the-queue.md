---
id: bugs/cached-reply-lifetime-starts-after-the-queue
type: bug
title: A reply that waited to be written lives its whole x-gateway-cache-ttl from the write, not from the answer
status: active
severity: low
tags: [cache, redis, ttl]
related: [systems/caching]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/cache/BufferedReplyWrites.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/ResponseCache.kt
---

## Summary

`SET ... EX` gets the full lifetime however long the reply waited in the queue. A lookup checks the entry's age against the team's lifetime and `max-age`, but not against the shorter lifetime the client asked for when it was stored.

## Symptom

Found in the review of CACHE-01, on virtual time in `BufferedReplyWritesTest`. The port took 1 s for each write, as with a hung Redis. After 60 waiting replies, one with a lifetime of 1 s was handed to the port at 60 s, still with `CacheTtl(1)`. It would then answer at an age of 60 to 61 s, for a client that allowed 1 s.

It needs a slow or hung Redis and a client that sends `x-gateway-cache-ttl`. The wait is at most about 64 s, the queue's 64 places at 1 s each. The team's own lifetime is not affected, because the lookup checks it.

## Root cause

`BufferedReplyWrites.store` passes `minOf(write.ttl, lifetime)` and does not subtract the time since `reply.storedAt`.

## Fix

Fixed in CACHE-01 (Roadmap: CACHE-01). `BufferedReplyWrites` marks the time of the offer, takes the whole seconds since then from the lifetime just before the `SET`, and drops the reply as `EXPIRED` when nothing is left. Whole seconds, because a lifetime of 1 s would otherwise never be stored; the entry can outlive its lifetime by less than a second.

## Prevention

`BufferedReplyWritesTest` "the time a reply waited is taken from its lifetime" and "a reply that waited for its whole lifetime is dropped and counted, and one that did not is stored", both red before. "a wait of less than a second takes nothing" is red when the wait is rounded up.
