---
id: bugs/gateway-with-old-settings-erases-token-debt
type: bug
title: A gateway that does not know a new token limit yet erases the debt other gateways charged
status: active
severity: low
tags: [redis, lua, rate-limit, replicas]
related: []
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/resources/redis/rate_limit.lua
---

## Summary

The script stores 0 for a limit it is called without. A gateway with settings up to 30 s old, on which the team has a request limit only, clears the team's tokens with each admitted call.

## Symptom

Found in the review of RL-01, by running the script. A bucket with 5000 tokens charged on a limit of 1000 refused with a wait of 240 055 ms. One admission with the limits (100 requests, no tokens) followed, and the next one with both limits passed with 1000 tokens left.

## Root cause

`rate_limit.lua:18` returns `after = 0` for a limit of 0, and `rate_limit.lua:42` stores it over the saved value.

## Fix

Fixed in RL-01 (Roadmap: RL-01). Each bucket has its own time (`ra`, `ta`), and a bucket whose limit the caller does not name is left as stored. The key then never expires sooner than before and is not deleted.

Tests, red before the fix: "a limit a call does not name keeps its use, which drains until it is named again" in `RateLimiterContract`, and "a key lives as long as the use of a limit the call does not name".
