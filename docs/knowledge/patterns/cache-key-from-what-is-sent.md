---
id: patterns/cache-key-from-what-is-sent
type: pattern
title: A cache key covers everything sent upstream but a short list of named exclusions, so an unknown member can cost a hit and never give a wrong one
status: active
tags: [cache, hmac, json, hashing, openai-compat, testing]
related: [systems/caching, patterns/typed-core-with-json-extras, patterns/architecture-rule-with-violating-fixture, gotchas/json-number-literals-normalise-through-big-decimal]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKeys.kt
  - gateway-core/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKeysTest.kt
  - gateway-core/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKeyCoverageTest.kt
  - gateway-core/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/core/cache/CacheKeyGoldenTest.kt
  - gateway-providers/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/cache/CacheKeyUpstreamOracleTest.kt
---

## Summary

A false hit gives a wrong answer with no sign of it; a false miss costs one call. So the key covers the whole request as it would be sent, minus a list of members named one by one. A member nobody has heard of is in the key on the day a client first sends it.

## Details

Canonical use: `CacheKeys`, for the exact response cache ([caching](../systems/caching.md)).

- **Hash the parsed request, not the client's bytes.** Whitespace and escapes are settled, and a redactor that runs earlier is respected.
- **Exclude by name, for two reasons together:** the provider documents that the member does not shape the answer, and clients vary it between equal requests. One reason alone leaves it in, which costs nothing.
- **Sort only where order means nothing:** here the members of the request, a message and a text part. Deeper, keep the client's order, because a tool's or a schema's text goes to the model as written.
- **Keep literals.** `1` and `1.0`, and `null` and absent, are different keys. A default belongs to the provider and can change.
- **Encode without ambiguity.** Each value has a type tag, and text and collections their length, so `["ab","c"]` and `["a","bc"]` differ. Text goes in as UTF-16 code units: UTF-8 replaces an unpaired surrogate, so two texts could become one.
- **Use an HMAC, with a secret derived for this use.** Key names show in `MONITOR`, `SLOWLOG` and scans, and a plain hash confirms a guessed prompt.
- **Name a version in the key,** for the encoding and the stored form. Old and new replicas then miss each other's entries.

Four tests hold it, each for another way to break it:

| Test | Fails when |
|---|---|
| `CacheKeysTest`, 10 000 seeded changes | one change to a request leaves the key as it was |
| `CacheKeyUpstreamOracleTest`, 10 000 pairs per adapter | equal keys give other upstream bodies |
| `CacheKeyCoverageTest`, declared fields against a list | a typed field is added that the encoder does not know |
| `CacheKeyGoldenTest`, one fixed key | the encoding changes with no new version |

## Why

- Over a list of members that count: a member missing from it is a false hit. LiteLLM's key works that way unless configured, read from a summary of [its source](https://github.com/BerriAI/litellm/blob/main/litellm/caching/caching.py).
- Over a hash of the raw body, as [Cloudflare's gateway](https://github.com/cloudflare/cloudflare-docs/blob/production/src/content/docs/ai-gateway/features/caching.mdx) documents: safe, but a per-call `metadata` makes every request a miss.
- Over canonical JSON (RFC 8785): it sorts every depth and turns numbers into doubles, so different schemas or literals could share a key.
- Decided in ADR-CACHE-01-001 and -002 ([CACHE-01](../../specs/CACHE-01-exact-response-cache.md)).

## Gotchas / pitfalls

- Promoting a member from `extras` to a typed field takes it out of the key in silence. Only the coverage test sees it.
- What the adapter adds from configuration, such as a base URL or a default `max_tokens`, is not in the request, so not in the key.
- An excluded member the adapter validates can get a hit where a miss would be a 400.
- The oracle test proves nothing without both kinds of pair. It asserts how many had equal keys and how many had other bodies.
- Exclude a name only at the level where it has that meaning. `user` inside a message or a tool schema still counts.
