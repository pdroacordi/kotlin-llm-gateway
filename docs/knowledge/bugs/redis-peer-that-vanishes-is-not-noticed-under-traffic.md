---
id: bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic
type: bug
title: With calls in flight, a Redis host that vanishes is not noticed for minutes, and limits stay off
status: active
severity: high
tags: [redis, lettuce, rate-limit, tcp]
related: [gotchas/tcp-keepalive-does-not-run-while-data-is-unacknowledged]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
---

## Summary

RL-01 sets TCP keep-alive (idle 5 s, every 1 s, 3 times) to notice a peer that vanished. It has no effect while a command is unacknowledged, which is always the case under traffic.

## Symptom

Found in the review of RL-01. A Lettuce 7.5.2 client with the options of `RedisConnection` ran in a network namespace, and iptables then dropped every packet to Redis. With no commands the dead connection was noticed after 21.8 s. With one command every 100 ms it was still not noticed after 120 s, when the test ended. Until it is, every limited call is let through unchecked after the 100 ms timeout, or at once when 10 000 commands wait, even if a new Redis already answers at the address.

## Root cause

`RedisConnection.kt:132` sets only the keep-alive. Linux does not send keep-alive probes while sent data is unacknowledged; retransmission decides then, and `tcp_retries2` = 15 gives up after about 15 minutes.

## Fix

Fixed in RL-01 (Roadmap: RL-01). `SilenceWatch` closes the channel when nothing was read for 5 s after a command timed out, and Lettuce reconnects. A late answer counts as heard, so the deadline no longer cancels the command. `tcpUserTimeout` was not taken: it needs a native transport, and does not notice a process that hangs.

`RedisRateLimiterFailureIntegrationTest`, through a proxy that swallows every byte while calls go on: "under traffic a Redis that vanishes is left for a new connection within seconds" was red before the fix. "a Redis that only answers late keeps its connection" is red when the deadline cancels the command. The packet-drop experiment above was not repeated.
