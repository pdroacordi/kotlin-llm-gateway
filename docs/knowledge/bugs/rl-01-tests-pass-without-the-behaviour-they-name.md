---
id: bugs/rl-01-tests-pass-without-the-behaviour-they-name
type: bug
title: Three RL-01 behaviours can be removed with every test green, and one test fails when run alone
status: active
severity: low
tags: [tests, rate-limit]
related: [bugs/gw-04-tests-pass-without-the-behaviour-they-name]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RateLimitScript.kt
  - gateway-infra/src/main/resources/redis/rate_limit.lua
  - gateway-app/src/integrationTest/kotlin/io/github/pdroacordi/llmgateway/gateway/app/ratelimit/RateLimitAcrossGatewaysTest.kt
  - gateway-app/src/test/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/SnapshotRefresherTest.kt
---

## Summary

Mutations in the review of RL-01 left the tests green, and `SnapshotRefresherTest` depends on the class that ran before it.

## Symptom

- `publishOn(Schedulers.parallel())` removed from `RateLimitScript.run`: all Redis tests of `gateway-infra` pass. `RateLimitRouteTest` makes its hop in the fake.
- `math.max(0, ...)` removed from the elapsed time in `rate_limit.lua`: all of them pass.
- `tokens charged on one gateway refuse on the other` (read, not mutated): its loop also calls the second gateway, whose own charge is enough for the 429.
- `each line names its snapshot and what can be missing` fails when `SnapshotRefresherTest` runs alone or first: `./gradlew :gateway-app:test --tests '*SnapshotRefresherTest'`.

## Root cause

No test looks at the thread a decision resumes on, or moves `at` into the future. `SnapshotRefresherTest` picks its lines by `"SnapshotRefresher  "`, with the two spaces of Spring Boot's log pattern, which exists only after some Spring context has started in the JVM; before that Logback writes `SnapshotRefresher -- `.

## Fix

Fixed in RL-01 (Roadmap: RL-01). Each mutant was run and reverted.

| Test | Mutant | Red |
|---|---|---|
| `RedisRateLimiterIntegrationTest`, "a decision goes on off the thread that reads Redis" | no `publishOn` | goes on on Lettuce's thread |
| `RateLimiterContract`, "a clock that steps back ..." | no clamp of the elapsed time | the wait grows |
| `RateLimitAcrossGatewaysTest`, "tokens charged on one gateway refuse on the other" | a bucket per connection | expected 429, was 200 |
| `RedisAuthenticationIntegrationTest` (new) | the password not passed on | both accepted users unchecked |

`SnapshotRefresherTest` reads its lines with a `ListAppender` and passes alone. The other tests of RL-01 that read the output match message text, or a level that Logback's own format writes too.
