---
id: bugs/rate-limit-refusal-leaves-a-bucket-that-no-longer-fits
type: bug
title: A refused team stays refused while Redis's clock is behind the bucket, and is let in early after its limit is lowered
status: active
severity: medium
tags: [redis, lua, rate-limit]
related: []
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/resources/redis/rate_limit.lua
---

## Summary

The script writes nothing on a refusal. A bucket whose `at` is in the future, or whose expiry was computed for a higher limit, is therefore not corrected while the team is refused.

## Symptom

Found in the review of RL-01, by running the script on Redis 7.0.15. Clock: a team at its limit of 5 had `at` moved 1 h ahead (and its expiry removed), as after a clock step back or a failover. It was refused with a wait of 11 982 ms, and 13 s later again with 11 982 ms; the wait never falls until the clock passes `at`. RL-01 section 5 says such a clock "drains nothing for that step". Lowered limit: 500 tokens used of 1000, then a limit of 100. The refusal named a wait of 240 592 ms, but the key kept its expiry of 31 s, after which the bucket is empty and a full burst passes.

## Root cause

`rate_limit.lua:15` clamps the elapsed time to 0, and only the `allowed` branch at `rate_limit.lua:36` writes `at` and the expiry. The expiry is an absolute time of the same clock, so it does not end the first case earlier.

## Fix

Fixed in RL-01 (Roadmap: RL-01). A refusal stores the level and the time of a bucket whose time is ahead of the clock, and moves the expiry when the time is ahead or the expiry is earlier than the reset. It compares with the reset, not `reset + 1000` ms: the second refusal would already be under that, and each one would write.

Tests: "a clock that steps back drains nothing for that step, and time counts on from there" in `RateLimiterContract`, and "a refusal on a lowered limit makes the key live until the new reset, once"; both red before the fix. "a refusal writes nothing while the clock and the expiry fit" is red when every refusal writes, which would starve a team with a tiny limit.
