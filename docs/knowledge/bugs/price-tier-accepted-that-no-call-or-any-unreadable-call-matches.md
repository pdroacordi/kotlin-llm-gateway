---
id: bugs/price-tier-accepted-that-no-call-or-any-unreadable-call-matches
type: bug
title: The price API accepts the tiers default, which no call has, and unrecognised, which every unreadable tier has
status: active
severity: medium
tags: [cost, admin, openai]
related: [systems/provider-adapters]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PriceRequestReader.kt
  - gateway-core/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/core/chat/ServiceTier.kt
  - gateway-providers/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/providers/openai/OpenAiUsageReader.kt
---

## Summary

`service_tier` is checked only against the pattern. `default`, OpenAI's own name for its base tier, gives a row no call can match; `unrecognised` gives a row that prices every tier the adapter could not read.

## Symptom

Found in the COST-01 review.
- `{"provider":"openai","service_tier":"default",...}` is accepted and shows `in_effect: true`, while the adapter reports `standard` for those calls, so they are `NO_PRICE` (read in the code).
- With a row at `unrecognised`, a usage whose reported tier was `Bad Tier` came back `Priced` (run in a throwaway test). ADR-024 wants it unpriced.

## Root cause

`OpenAiUsageReader.tier` maps `default` to `standard`, and `PriceRequestReader.serviceTier` does not know that. `ServiceTier.UNRECOGNISED` is the plain text `unrecognised`, which `ServiceTier.parseOrNull` also accepts.

## Fix

`PriceRequestReader.serviceTier` refuses `unrecognised` for every provider, and a provider's own names for its base tier, which are data in `ProviderNames.BASE_TIER_ALIASES`: `default` for `openai`, the constant `OpenAiUsageReader` maps with. Both give 400 with param `service_tier`. Anthropic's base tier is already `standard`, so it has no alias.

Still accepted: an Anthropic tier that spells out a base geography, such as `geo-global`. The adapter never reports one, so the row would charge nothing.

The Symptom and Root cause lines describe the code before the fix. Commit: the COST-01 commit (Roadmap: COST-01).

## Prevention

`PriceRouteTest`: `a service_tier no call is billed at gives 400, and its value is not echoed` and `default is an alias of openai only`.
