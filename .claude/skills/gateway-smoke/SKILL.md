---
name: gateway-smoke
description: Exercise kotlin-llm-gateway end to end over HTTP against the local stack and the mock provider - auth, completions, SSE streaming, rate limits, cache hits, guardrail blocks, fallback, traces, ledger rows, agent runs - and write a run report to docs/knowledge/runs/. Use after any change observable over HTTP, when the user says "smoke", "testa de ponta a ponta", "sobe e testa", and for a k6 load run ("load test", "teste de carga").
---

# gateway-smoke

Tests prove the code is correct in isolation; a smoke run proves the deployed pieces agree (headers, SSE framing, Redis keys, spans, ledger rows). Usually run by the `gateway-tester` agent.

## Ground rules

- **Never a real provider.** Route every model to `mock-provider` (`:8090`). A live check needs the user's go-ahead (it costs money) and is a separate, labelled run.
- **You own the apps you start, not the infra.** Start `gateway-app` / `agent-app` in the background, wait for health, run, then stop them. Leave the compose stack as you found it; never `down -v`.
- **Serial only.** Another smoke, eval or migration on the same stack corrupts both runs.
- **Evidence, not impressions.** Every finding carries the request, the status, the relevant headers or body excerpt, and the Redis key, span or row that proves it.
- Logs and raw outputs go to the scratchpad; only the report goes in the repo.

## Steps

1. **Stack up:** `docker compose -f deploy/compose.yaml ps`; start what is missing with `up -d --wait` and note that you started it; then `bash tools/smoke/stack-check.sh` (a FAIL is a finding: quote it).
2. **Apps:** `./gradlew :gateway-app:bootRun` (and `:agent-app:bootRun` when agents are in scope) in the background with the `local` profile; poll `GET /actuator/health` until `UP`, at most 90 s. A start failure is the finding: quote the log. Start `mock-provider` too if the stack does not run it (`./gradlew :mock-provider:bootRun` in the background, health on `:8090`), with the latency the run needs (`MOCK_DEFAULTS_LATENCY_TTFT`, `MOCK_DEFAULTS_LATENCY_PER_TOKEN`), and `POST :8090/__mock/reset` before the scenarios.
3. **Seed:** create the teams, keys, routes, prices and policies the scenarios need through the admin API (never by SQL, so the API itself is exercised). Scenario scripts live in `tools/smoke/`.
4. **Scenarios:** run the ones the item touches, plus the baseline (auth, one completion, one stream):
   - Auth: missing or bad key gives 401 with the OpenAI error envelope.
   - Errors: an unknown route gives 404 with the OpenAI envelope and `x-request-id`; `x-client-request-id` is echoed.
   - Completion: 200, body matches the OpenAI schema, `usage` present, response headers carry request ID and cost; `x-gateway-deployment` present; the gateway's `x-request-id` is in the mock's journal as `x-client-request-id`; no prompt text in the gateway log.
   - Upstream errors: a scenario on the mock gives the mapped row (`tools/smoke/chat-completions.sh`).
   - Stream: `curl -N` shows `data:` chunks then `data: [DONE]`; first byte before the mock's full latency (no buffering); with `perTokenMs` set, chunks arrive spread over the stream, not at once; `x-gateway-deployment`, `x-accel-buffering: no`; without `include_usage` no `usage` member; a mid-stream fault ends with one `data: {"error":...}` frame, no `[DONE]`, a clean end; a client disconnect gives `client_cancelled` at the mock and one `Stream cancelled` line with the request ID (`tools/smoke/streaming.sh`).
   - Rate limit: `bash tools/smoke/ratelimit.sh`: a burst over the team limit gives 429 with `retry-after` and the limit headers; the other team is unaffected; a second key of the team is refused too; an invalid body from a refused team is a 429 and never reaches the mock; the tokens in Redis equal the reply's `total_tokens` for a chat, a stream and an embedding. It resets the mock, takes about a minute, and leaves about 15 teams and 300 ledger rows that cannot be deleted; its buckets expire within 6 minutes. `GATEWAY2=<url>` adds one limit over two gateways on the same Postgres and Redis. `REDIS_FAULT=1` stops and pauses compose Redis, which empties it; with `GATEWAY_LOG=<log>` it also checks for one WARN, one INFO and no ERROR, so start the gateway fresh: the WARN comes at most once a minute. `GATEWAY_LOG` alone checks that no key, prompt or Redis address is in the log.
   - Cache: the second identical request is a hit (header), with no call reaching the mock (`/__mock/stats` `lastSeq` unchanged); a different team misses.
   - Guardrail: a prompt with a CPF is redacted before the mock sees it (`/__mock/requests?since=<seq>` body; `/__mock/stats` and `/__mock/requests` wait up to `mock.journal.read-wait`, 250 ms, for requests in flight, so read them straight after a response, and expect that delay while a request is held); a blocked prompt gives the documented error and no provider call.
   - Fallback: the mock set to fail the primary model (`PUT /__mock/scenarios/<model>` with an error step); the request succeeds on the fallback, and the span shows both attempts.
   - Trace: `bash tools/smoke/tracing.sh`, with the whole stack up and no other client on the gateway: spans, tokens, request ID, a caller's `traceparent` as a link, and no canary in any trace. `GATEWAY_LOG=<log> COLLECTOR_FAULT=1` adds the collector outage; it stops and restarts `otel-collector`, and needs a freshly started gateway, because the WARN comes once in 5 minutes. Shutdown with the collector stopped is by hand. To look at one trace, the Jaeger API (`:16686/api/v3/traces?query.service_name=gateway-app&query.start_time_min=<RFC 3339>&query.start_time_max=<RFC 3339>`, or `/api/traces/<trace id>`; Jaeger 2.22 answers the old `/api/traces?service=` search with 404, systems entry `local-stack`); expected spans and attributes are in the systems entry `observability`. `stack-check.sh` traces appear as service `llmgw-stack-check`.
   - Cost: `bash tools/smoke/prices.sh` for the catalog: 401s, refused members with their `param`, a price that supersedes another, a scheduled one, 405s. It resets the mock. Its rows cannot be deleted: the seeded ones stay on the mock models' names, the rest on names of the run. `PG_FAULT=1` pauses and unpauses compose Postgres. A restart and two gateways are by hand. A script that needs prices sources `tools/smoke/seed-prices.sh` after `team-key.sh` and calls `seed_prices` (invented prices of the mock models). `bash tools/smoke/ledger.sh` for the cost of a call and its ledger row: one row per billed call with the catalog price times usage, equal to `x-gateway-cost-usd` or `llmgw.cost_usd`; no row for a 429; `usage_unknown` for a call the client left; 200 calls, 200 rows. It resets the mock, seeds prices, and leaves a team and about 280 rows that cannot be deleted. `PG_FAULT=1` with `GATEWAY_LOG=<log>` pauses compose Postgres for 5 s and checks the writer's lines. SIGTERM and SIGKILL are by hand.
   - Agents: register an agent, start a run, kill the app mid-run, restart, and the run resumes without repeating a completed step.
5. **Load** (only when asked, or for OPS items): k6 from its container against the gateway with the mock at a fixed latency and `MOCK_JOURNAL_CAPTURE_BODIES=false`; record p50/p95/p99 gateway overhead, error rate and throughput. Scripts in `tools/load/`.
6. **Stop** the apps you started; confirm the ports are free.
7. **Report:** `docs/knowledge/runs/YYYY-MM-DD-<slug>.md` from `runs/_template.md`, indexed in `docs/knowledge/INDEX.md`. State what a smoke run cannot show (behaviour under real provider latency, multi-replica effects when only one replica ran).

A failed scenario goes back to the implementer with the evidence. Do not fix source code inside a smoke run.
