---
id: gotchas/mono-from-future-logs-a-failure-after-the-deadline
type: gotcha
title: Mono.fromFuture with cancellation suppressed logs a failure that comes after the deadline, one ERROR with a stack per future
status: active
tags: [reactor, lettuce, redis, logging, timeout]
related: [systems/rate-limiting, bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic, runs/2026-12-28-smoke-ratelimit]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/Outcome.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RateLimitScript.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
---

## Summary

`Mono.fromFuture(supplier, true)` followed by `timeout` leaves the future running after the deadline. If it then fails, nobody is subscribed, and Reactor 3.8.8 hands the error to `Operators.onErrorDropped`, which logs it at ERROR with its stack and message.

## Details

- RL-01 suppresses the cancellation so that a late answer can show that Redis is slow and not gone. When the dead connection was closed, every command still waiting failed at once. The smoke run counted 2092 lines and 10.6 MB in 0.4 s at 400 calls/s, on the one thread that reads Redis ([run](../runs/2026-12-28-smoke-ratelimit.md)).
- The message can hold what must not be logged: `RedisConnection.open` logged `Unable to connect to 127.0.0.1/<unresolved>:6390`.
- The outage tests did not see it: they listened to the limiter's own logger, or hung Redis for less than the 5 s after which the connection is dropped.

## How to handle it

Make the outcome a value before Reactor sees it, and unwrap it after the deadline: `future.handle { value, failure -> ... }`, here `Outcome.of` and `getOrThrow`. A late failure is then a dropped value, which is logged at DEBUG at most, so its `toString` must not hold the failure's text either.

Do not turn off the `reactor.core.publisher.Operators` logger or set `Hooks.onErrorDropped`: both hide dropped errors of the whole process.

A test for it listens on the root logger. `RedisRateLimiterFailureIntegrationTest` "commands that still wait when a dead connection is dropped log nothing" and "attempts to open a connection to a server that never answers log no address" were red before the fix.
