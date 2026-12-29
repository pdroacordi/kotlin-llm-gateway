---
id: patterns/one-lua-script-per-decision
type: pattern
title: State that several replicas read, judge and change is one Redis key and one Lua script, on Redis's clock
status: active
tags: [redis, lua, atomicity, concurrency, replicas, testing]
related: [systems/rate-limiting, patterns/port-fake-proved-by-a-shared-contract-test, bugs/rate-limit-refusal-leaves-a-bucket-that-no-longer-fits, bugs/gateway-with-old-settings-erases-token-debt, bugs/team-store-timeout-resumes-on-default-executor]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/resources/redis/rate_limit.lua
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RateLimitScript.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
  - gateway-core/src/testFixtures/kotlin/io/github/pdroacordi/llmgateway/gateway/core/ratelimit/RateLimiterContract.kt
---

## Summary

A decision that depends on shared state and changes it, such as "is there room, then take it", must be one step, or two replicas both see the last free place. Put the read, the decision and the write in one Lua script. Redis runs a script with no other command in between.

## Details

- **One script for every operation.** `rate_limit.lua` takes "what must fit" and "what to add", so admitting, charging, reserving and giving back are the same arithmetic with other numbers.
- **Keys in `KEYS`, the rest in `ARGV`.** Every key the script touches is passed in, and keys that go together share a `{hash tag}`, so the script also runs on a Cluster. The policy, here the limits, is an argument: Redis holds the state and not the configuration.
- **Redis's clock.** `redis.call('TIME')` inside the script is one clock for all replicas. Clamp the elapsed time at 0, since after a failover the clock can be behind the stored time.
- **The key expires when it says nothing.** Choose the state so that an absent key means the same as an idle one; then expiry, eviction and a restart need no code.
- **Integers out.** Redis cuts a Lua number to an integer in the reply, so round in the script and return integers. Store with `string.format`: Lua's `tostring` keeps 14 digits, and a time in microseconds has 16.
- **`EVALSHA`, then `EVAL` on `NOSCRIPT`.** That repeat is safe because the script did not run. No other is: after a timeout or a lost connection the step may have been applied. Turn off the client's own replay (`RedisConnection.kt`, `replayFilter` and `REJECT_COMMANDS`).
- **One deadline** over both attempts, and a defined answer when it passes (here `Admission.Unchecked`).
- **The arithmetic is tested twice.** A fake in core's `testFixtures` repeats it, and one abstract contract test runs on the fake and on the script ([pattern](port-fake-proved-by-a-shared-contract-test.md)). The contract has an abstract `advance(duration)`: the fake moves its time source, and the Redis version moves the stored time back, so the script needs no test-only argument and no test waits.
- **Atomicity has its own test:** many callers over two connections on a small limit (`RedisRateLimiterConcurrencyTest`).

## Why

- Over read, decide and write from the JVM: two round trips and a race between them.
- Over `WATCH` and `MULTI`: optimistic, so a busy key means retries.
- Over a lock in Redis: more round trips, and a holder that dies leaves it to its expiry.
- Sources: scripts are atomic, and their effects and not their text are replicated, which is what allows `TIME` before a write ([Redis scripting](https://raw.githubusercontent.com/redis/docs/main/content/develop/programmability/eval-intro.md)); hash tags ([Cluster specification](https://raw.githubusercontent.com/redis/docs/main/content/operate/oss_and_stack/reference/cluster-spec.md)); the same shape in [Upstash's rate limit scripts](https://github.com/upstash/ratelimit-js/blob/main/src/lua-scripts/single.ts), and as a module in [redis-cell](https://github.com/brandur/redis-cell/blob/master/README.md).

## Gotchas / pitfalls

- "Writes nothing on a refusal" is right only while the stored state still fits. A time ahead of the clock, or an expiry computed for another limit, has to be corrected on a refusal too ([bug](../bugs/rate-limit-refusal-leaves-a-bucket-that-no-longer-fits.md)).
- State the caller did not name must be left as it is. Callers can hold different configuration for a while, and storing 0 for a missing limit erased what others had charged ([bug](../bugs/gateway-with-old-settings-erases-token-debt.md)).
- Lua numbers are doubles. Check the resolution of the largest value: an absolute time in microseconds, about 1.8e15, resolves 0.25 µs.
- A script blocks Redis while it runs, so it stays short and touches a fixed number of fields.
- A test that never moves the stored time into the future does not see the clamp.
- Not for state that must survive: a restart or a failover can lose the last writes.
