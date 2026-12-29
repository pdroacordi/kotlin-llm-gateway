---
id: bugs/cache-stores-an-anthropic-answer-whose-end-is-unknown
type: bug
title: An Anthropic answer with an unknown or missing stop_reason is stored and replayed as a complete one
status: active
severity: medium
tags: [cache, anthropic, finish-reason]
related: [systems/caching, systems/provider-adapters]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/anthropic/AnthropicResponseReader.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CachedReply.kt
---

## Summary

CACHE-01 keeps out a reply that ends for "an unknown or missing reason". On the Anthropic path the adapter has already turned both into `stop`, so the rule never sees them.

## Symptom

Found in the review of CACHE-01. `AnthropicResponseReader` read four bodies with the text `The answer is` and reported usage, and each result went to `ResponseCache.offer` with a slot. Replies offered to the store:

| `stop_reason` | Offered |
|---|---|
| `end_turn` | yes |
| `max_tokens` | no |
| `output_budget_exhausted`, a made-up value | yes |
| `null` | yes |

If Anthropic adds a stop reason that means a cut answer, every such answer of a team with the cache on is replayed for up to 24 hours. Without the cache the harm ends with the one call.

## Root cause

`AnthropicStopReasons.finishReason` gives `STOP` for a value it does not know, and `finishReason(tree)` reads a missing one as `end_turn` (ADR-GW-03-010, ADR-GW-03-021: a strict SDK can fail on a value outside OpenAI's enum). `ChatChoice.isComplete` in `CachedReply.kt` sees only the translated value. `StorableReplyTest` covers `a_new_reason` and null as OpenAI would pass them through, so it is green.

## Fix

Fixed in CACHE-01 (Roadmap: CACHE-01). `ProviderResult.Completed` has `endKnown`, true unless an adapter says otherwise. `AnthropicResponseReader` sets it to false for a `stop_reason` that is missing, not a string or not in its table, and `unstorable()` then gives `INCOMPLETE`. The client still gets `stop`.

The stream decoder makes the same translation. Streams are not cached; CACHE-04 has to carry the flag there.

## Prevention

`StorableAnswersTest` in `gateway-providers` takes bodies through both real readers to `ResponseCache.offer`: an unknown, a null, a numeric and a missing end are not offered, and known ones are. Red with the flag not set. `StorableReplyTest` "an end the adapter did not know is not, whatever the client is told" holds the rule in core.
