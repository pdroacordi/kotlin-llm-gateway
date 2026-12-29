---
id: gotchas/netty-adaptive-allocator-parks-while-it-expands-its-magazines
type: gotcha
title: Netty's adaptive allocator can park an event loop while it expands its magazines, and BlockHound then fails a request at random
status: active
tags: [netty, blockhound, testing, flaky-test]
related: []
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-app/src/integrationTest/kotlin/io/github/pdroacordi/llmgateway/gateway/app/chat/AnthropicBlockHoundIntegrationTest.kt
---

## Summary

Netty 4.2.19's default allocator takes a `StampedLock` in `AdaptivePoolingAllocator$MagazineGroup.tryExpandMagazines`. When event loops contend for it, one parks inside a socket read, and BlockHound reports `jdk.internal.misc.Unsafe#park`.

## Details

- `AnthropicBlockHoundIntegrationTest` failed in 2 of 2 full `./gradlew build` runs of 2026-12-28 with one failed stream in 2000: `Provider stream failed: ... exception=reactor.blockhound.BlockingOperationError`. The same test then passed in more than 30 runs alone or with its own module.
- A temporary BlockHound callback caught a park once, in the fifth `integrationTest` run over all modules: `StampedLock.writeLock` < `AdaptivePoolingAllocator$Magazine.free` < `tryExpandMagazines` < `EpollRecvByteAllocatorHandle.allocate` < `epollInReady`. No frame is ours. The two earlier failures logged no stack, so that they had this cause is inferred.
- RL-01's `RateLimitAcrossGatewaysTest` captured the same park again, this time on a `parallel` thread that was writing a 429: the call got a 500. It failed 6 of 14 runs with four calls at a time and 0 of 14 with one, so the test sends one at a time until the allowance exists (FND-07).
- The log line names only the error's class, so the test's output alone cannot tell this from a block of ours.

## How to handle it

Open (FND-07): there is no allowance yet. Before calling a BlockHound failure ours, get its stack from `BlockHound.Builder.blockingMethodCallback`, and hand the text to another thread, because writing a file inside the callback is itself a blocking call. A fix would be a named allowance for `tryExpandMagazines`, as `ScramNonceBlockHoundIntegration` does for its call.
