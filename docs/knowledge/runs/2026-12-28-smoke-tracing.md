---
id: runs/2026-12-28-smoke-tracing
type: run
kind: smoke
title: Request tracing end to end, gateway to otel-collector to Jaeger, against mock-provider - span trees, links, leaks, collector outage, shutdown, added latency; first real run of tracing.sh
status: active
build: 11e1534 + uncommitted OBS-01
area_tested: "OBS-01 server, auth and model-call spans, OTLP export, collector outage, shutdown flush; tools/smoke/tracing.sh first real run; regression of chat-completions.sh, streaming.sh, embeddings.sh, anthropic.sh, auth.sh"
verdict: pass-with-findings
tags: [smoke, obs-01, tracing, opentelemetry, jaeger, collector-outage, shutdown, latency, canary, regression]
related: [systems/local-stack, systems/mock-provider, gotchas/reactor-netty-close-completes-the-write-mono-normally, gotchas/reactor-netty-stop-waits-dispose-timeout-and-quiet-period, bugs/reporting-span-exporter-logs-every-flap-of-the-collector, runs/2026-11-05-smoke-embeddings]
created: 2026-12-28
updated: 2026-12-28
source_files:
  - tools/smoke/tracing.sh
  - gateway-app/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/app/trace/ServerSpanDecorator.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/OtelTracing.kt
  - gateway-infra/src/main/kotlin/io/github/pdroacordi/llmgateway/gateway/infra/otel/ReportingSpanExporter.kt
---

## What was run

- Stack: `deploy/compose.yaml`, 7 services. One `gateway-app` (profile `local`, sampling 1.0) and one `mock-provider`, both boot jars on JDK 25, on a 4-core Linux host. No real provider.
- The gateway jar (15:47) is older than the last edit of `ReportingSpanExporter.kt` (16:13). Its classes are byte-identical to the compiled tree, so the run covers the tree. Nothing was rebuilt.
- Mock latency 0 ms, except where a row says otherwise.
- Shutdown time: `kill -TERM` to process exit, polled every 20 ms, after 5 chats.
- Latency: a fresh gateway per run in the order on, off, off, on, off, on, on, off; per run 2000 warm-up calls, then 3 blocks of 200 sequential chats on one keep-alive connection. "Off" is a blank `LLMGW_TRACING_OTLP_ENDPOINT`.

## Results

| Scenario / metric | Expected | Observed | Result |
|---|---|---|---|
| `stack-check.sh`, before and after | 12 PASS | 12 PASS, twice | pass |
| `tracing.sh`, scenarios 1 to 5 | all pass | 38 PASS, 0 FAIL | pass |
| `tracing.sh`, `COLLECTOR_FAULT=1`, fresh gateway | 50 x 200, one WARN, no ERROR, recovery | 43 PASS, 0 FAIL: 50 x 200, 1 WARN, 0 ERROR, traces arrive again | pass |
| Raw Jaeger reply: chat, stream | section 5 tree and attributes | 3 spans each, request ID and tokens (11 in, 16 out) equal to the reply; stream has time to first chunk | pass |
| Raw Jaeger reply: mock 500 | `Error` on server and `chat`, `auth` unset | 502; status code 2 and `error.type=upstream_error` on both, `auth` unset | pass |
| Raw Jaeger reply: stream cut by the client, 200 ms per token | `llmgw.cancelled`, flagged estimate | both present, 999 ms span | pass |
| Inbound `traceparent`, `tracestate`, `baggage` | a link, none reaches the mock | link present; the mock's journal entry lists none of the three | pass |
| Scenario 7: shutdown, collector stopped (n=6) | at most 3 s longer than with tracing off | mean 6.71 s against 3.95 s off (n=5): +2.76 s | pass |
| Shutdown, endpoint accepts and hangs (n=4) | same | mean 7.03 s: +3.08 s; in-app gap about +3.0 s | pass, see below |
| Shutdown, collector up (n=6) | no visible cost | mean 3.93 s | pass |
| Added latency, first 200 calls per run (n=800 per arm) | measured, no threshold | p50 1.35 ms on, 1.34 ms off; p95 1.70 ms on, 1.77 ms off | inside the noise |
| Added latency, all blocks (n=2400 per arm) | same | p50 1.29 ms on, 1.26 ms off; p95 1.80 ms on, 1.63 ms off | inside the noise |
| Regression, default timeouts | 0 FAIL | chat 104, streaming 64, embeddings 240, anthropic 227, auth 34, live-openai-test (offline) 27 PASS; 0 FAIL | pass |
| Regression, `HANG=1` | 0 FAIL | chat 106, streaming 68, embeddings 243, anthropic 229 PASS; 0 FAIL | pass |
| Canaries in every gateway log, one at `LOGGING_LEVEL_WEB=TRACE` | 0 | 0 for prompts, completion, path, team keys, admin key, HMAC secret, provider key | pass |
| Canaries in Jaeger, regression window (868 server spans) | 0 | 0 for `canary`, `llmgw_`, `sk-`, `Bearer`, the `local` fakes | pass |
| `traceId` beside `requestId` | every line | 8466 lines read, 3 without: `/actuator/health`, untraced by design | pass |

**Shutdown.** The log gap from "Graceful shutdown complete" to "Provider pool closed" is 2.02 to 2.13 s with tracing off or the collector up, and 5.02 to 5.12 s with it stopped or hung. The difference is the 3 s `shutdown-timeout`. Process totals with tracing off spread over 3.46 to 4.37 s, so the 0.08 s above 3 s in the hung case is inside the noise.

**Latency noise.** Block p50s range over 1.18 to 1.45 ms on and 1.04 to 1.42 ms off. The p50 difference, 0.01 to 0.03 ms, is smaller than the spread within either arm. The run shows no measurable cost, and cannot show one below about 0.2 ms.

## Findings

1. **`llmgw.client.disconnected` never appears when a client leaves mid-stream** (low). 10 streams cut after 0.5 to 1.5 s gave 10 `llmgw.cancelled` on `chat` and 0 `llmgw.client.disconnected` on the server span. 5 non-stream calls cut at 0.5 s gave 5 of each. Section 5 of the spec says the attribute "may be missing"; here it was always missing. Probable cause, not traced: `ServerSpanDecorator` sets it on a `CANCEL` signal, and Reactor Netty completes the write normally on a close (the related gotcha). A query for disconnects on server spans misses every stream.
2. **Spans lost at shutdown are usually not reported** (low). With the collector stopped or hung, 9 of 10 shutdowns logged no "Exporting traces fails" line; `close()` returns at 3 s, before the 5 s `export-timeout` fails the batch.
3. **The outage WARN does not name a stopped collector** (low). It reads `Exporting traces fails (java.io.InterruptedIOException): 3 spans lost since start, queue drops not counted`. That is a timeout class; an operator cannot tell a stopped collector from a slow one.

`tracing.sh` needed no fix.

## What this run cannot show

- Real provider latency and errors, or more than one replica.
- Added latency under concurrency: calls were sequential. OPS-01 judges the 15 ms budget.
- Queue overflow: the outage sent about 150 spans against a queue of 2048.
- The repeat of the WARN after 5 minutes of outage.
- Scenarios left out: `auth.sh` with `PG_FAULT=1`, restart and two gateways; the stopped mock; the OpenAI-only start; `live-openai.sh`, which is paid.
