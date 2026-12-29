---
id: gotchas/tcp-keepalive-does-not-run-while-data-is-unacknowledged
type: gotcha
title: TCP keep-alive does not notice a dead peer while sent data is unacknowledged
status: active
tags: [tcp, lettuce, netty, redis]
related: [bugs/redis-peer-that-vanishes-is-not-noticed-under-traffic]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/redis/RedisConnection.kt
---

## Summary

On Linux the keep-alive timer sends no probe while the connection has unacknowledged data. A busy connection to a peer that vanished ends only when retransmission gives up, about 15 minutes with `tcp_retries2` = 15. Seen with Lettuce 7.5.2 and Netty 4.2.19.

## Details

Packets to Redis dropped with iptables in a network namespace, keep-alive at idle 5 s, interval 1 s, count 3:

| Client | Dead connection noticed after |
|---|---|
| idle | 21.8 s |
| one command every 100 ms | not within 120 s |
| the same, with `TCP_USER_TIMEOUT` at 8 s | 8.2 s |

`TCP_USER_TIMEOUT` is described in [tcp(7)](https://man7.org/linux/man-pages/man7/tcp.7.html).

## How to handle it

Set `TCP_USER_TIMEOUT` beside the keep-alive. Lettuce's `SocketOptions.tcpUserTimeout` needs the epoll or io_uring transport and throws on connect without one (`ConnectionBuilder`), so check `EpollProvider.isAvailable()` first. A process that is only paused still acknowledges data, so neither option notices it.
