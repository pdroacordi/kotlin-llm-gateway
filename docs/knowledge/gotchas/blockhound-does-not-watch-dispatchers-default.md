---
id: gotchas/blockhound-does-not-watch-dispatchers-default
type: gotcha
title: BlockHound lets a blocking call on Dispatchers.Default through
status: active
tags: [blockhound, coroutines, testing]
related: [gotchas/spring-coroutine-handlers-resume-on-default-executor-after-delay, bugs/team-store-timeout-resumes-on-default-executor]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/config/PriceCatalogRefresher.kt
  - gateway-app/src/integrationTest/kotlin/io/github/pdroacordi/llmgateway/gateway/app/admin/PricesEndToEndTest.kt
---

## Summary

With BlockHound 1.0.18 and kotlinx-coroutines 1.11.0 as this project wires them, the workers of `Dispatchers.Default` are not non-blocking threads. Code that blocks there passes every BlockHound test.

## Details

- In `gateway-app`'s test JVM, `Thread.sleep(5)` in a coroutine on `Dispatchers.Default` succeeded on `DefaultDispatcher-worker-1`. The same call on `Schedulers.parallel()` failed with `Blocking call! java.lang.Thread.sleepNanos0`.
- None of the coroutine jars on the classpath (`core`, `reactive`, `reactor`, `slf4j`, `test`) holds a BlockHound integration. kotlinx-coroutines ships one in `kotlinx-coroutines-debug`, which the project does not use. That adding it closes the gap is not tested here: the download was refused.

## How to handle it

Run the code under test on a thread BlockHound watches, as `PricesEndToEndTest` does with `Schedulers.parallel().asCoroutineDispatcher()`. This covers what is called, such as `PriceBook.refresh`, not the lines of the loop in `PriceCatalogRefresher`; review those by eye.
