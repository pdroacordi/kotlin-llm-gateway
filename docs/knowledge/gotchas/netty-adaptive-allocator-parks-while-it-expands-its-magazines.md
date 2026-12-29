---
id: gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines
type: gotcha
title: Netty's adaptive allocator can park an event loop while it expands its magazines, and BlockHound then fails a request at random
status: active
tags: [netty, blockhound, testing, flaky-test]
related: []
created: 2026-12-28
updated: 2026-12-29
source_files:
  - test-support/src/main/kotlin/io/github/pdroacordi/llmgateway/testsupport/NettyMagazineBlockHoundIntegration.kt
  - gateway-app/src/integrationTest/kotlin/io/github/pdroacordi/llmgateway/gateway/app/chat/AnthropicBlockHoundIntegrationTest.kt
---

## Summary

Netty 4.2.19's default allocator takes a `StampedLock` in `AdaptivePoolingAllocator$MagazineGroup.tryExpandMagazines`. When event loops contend for it, one parks inside a socket read, and BlockHound reports `jdk.internal.misc.Unsafe#park`.

## Details

- `AnthropicBlockHoundIntegrationTest` failed in 2 of 2 full `./gradlew build` runs of 2026-12-28 with one failed stream in 2000: `Provider stream failed: ... exception=reactor.blockhound.BlockingOperationError`. The same test then passed in more than 30 runs alone or with its own module.
- A temporary BlockHound callback caught a park once, in the fifth `integrationTest` run over all modules: `StampedLock.writeLock` < `AdaptivePoolingAllocator$Magazine.free` < `tryExpandMagazines` < `EpollRecvByteAllocatorHandle.allocate` < `epollInReady`. No frame is ours. The two earlier failures logged no stack, so that they had this cause is inferred.
- RL-01's `RateLimitAcrossGatewaysTest` captured the same park again, this time on a `parallel` thread that was writing a 429: the call got a 500. It failed 6 of 14 runs with four calls at a time and 0 of 14 with one.
- The log line names only the error's class, so the test's output alone cannot tell this from a block of ours.

## How to handle it

Handled for the `integrationTest` suites (FND-07): `NettyMagazineBlockHoundIntegration` in `test-support` allows `tryExpandMagazines` by name. The lock guards the growth of the magazine array and is not held across I/O. The `test` suites do not have `test-support` on their classpath and have not shown the park. With the allowance both tests passed 14 of 14 runs.

For any other BlockHound failure, get its stack from `BlockHound.Builder.blockingMethodCallback` before calling it ours, and hand the text to another thread, because writing a file inside the callback is itself a blocking call.
