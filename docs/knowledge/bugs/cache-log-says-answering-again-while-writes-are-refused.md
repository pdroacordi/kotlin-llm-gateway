---
id: bugs/cache-log-says-answering-again-while-writes-are-refused
type: bug
title: With a Redis that refuses writes, the log says the response cache is answering again while nothing is stored
status: active
severity: low
tags: [cache, redis, logging]
related: [systems/caching, bugs/reporting-span-exporter-logs-every-flap-of-the-collector]
created: 2026-12-29
updated: 2026-12-29
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisResponseCache.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/OutageLog.kt
---

## Summary

One successful `GET` counts as the recovery from failed `SET`s. A Redis that is full under `noeviction` refuses every write and still answers reads, so the last line an operator sees says that the cache recovered.

## Symptom

Found in the review of CACHE-01. The lines of `RedisResponseCacheFailureIntegrationTest` "a full Redis that does not evict refuses the store, and reads go on", with Redis still full at the end:

```
WARN Response cache not answering: cause=RedisCommandExecutionException lookups=0 writesNotConfirmed=1
INFO Response cache answering again: lookups=0 writesNotConfirmed=35
```

By reading, the pair repeats at most once a minute, so this is a wrong statement and not a flood.

## Root cause

`RedisResponseCache.ask` calls `outage.answered()` for every command, and `OutageLog` keeps one `recoveryIsNews` for reads and writes. In the limiter each step is a write, so there a success is a recovery.

## Fix

Fixed in CACHE-01 (Roadmap: CACHE-01). `OutageLog` remembers whether a read or a write reported the outage. The cache calls `readAnswered()` for every command but `SET`, and that ends only an outage of reads. An outage that a write reported ends with `answered()`, after a `SET` that worked. A read that fails in between does not change that. The limiter calls `answered()` as before, which ends both.

## Prevention

`RedisResponseCacheFailureIntegrationTest` "while a full Redis refuses writes, no read is reported as the recovery", and three cases of `OutageLogTest` on which success ends which outage. The integration test and two of the three were red without the fix.
