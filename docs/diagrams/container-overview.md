# Container overview

Updated: 2026-12-29 (target design; FND-03 note; FND-02 local stack; GW-03 provider selection; GW-04 auth and Postgres; OBS-01 traces; COST-01 prices; COST-02 usage ledger; RL-01 Redis; CACHE-01 the response cache)

```mermaid
flowchart LR
    clients["Client apps<br/>(OpenAI SDKs)"] -->|"/v1/*<br/>team key"| gw["gateway-app"]
    cli["llmgw CLI"] -->|"/v1/*, /admin/v1"| gw
    cli -->|"/agents/v1"| ag
    authors["Agent authors"] -->|"/agents/v1"| ag["agent-app"]
    platform["Platform team"] -->|"/admin/v1"| gw
    ag -->|"/v1/chat/completions<br/>agent team key"| gw
    ag --> agdb[("Postgres<br/>agents, runs, steps")]
    gw --> redis[("Redis<br/>rate-limit buckets,<br/>cached replies")]
    gw --> gwdb[("Postgres<br/>teams, settings, keys, routes,<br/>prices, ledger")]
    gw -->|"usage events, batched"| gwdb
    gw --> openai["OpenAI API"]
    gw --> anthropic["Anthropic API"]
    gw -.->|"dev and tests"| mock["mock-provider"]
    gw -->|OTLP| otel["OTel collector"]
    ag -->|OTLP| otel
    otel --> jaeger["Jaeger"]
    otel --> prom["Prometheus"]
    prom --> grafana["Grafana"]
    grafana -.->|datasource| jaeger
```

- The agent runtime reaches models only through the gateway (ADR-011).
- `gateway-app` reaches each provider through its own adapter and connection pool, chosen by `RoutingChatModelPort`. OpenAI is on by default, Anthropic off unless enabled (GW-03).
- `mock-provider` (`:8090`) answers the OpenAI and Anthropic paths with scripted tool calls on both, and exposes `/__mock` for scenarios, counters and the request journal (FND-03, GW-03).
- Built on the Postgres edge: `teams` and `team_keys` ([er-teams-and-keys](er-teams-and-keys.md), GW-04) and `model_prices` ([er-prices](er-prices.md), COST-01) and `usage_ledger` ([er-usage-ledger](er-usage-ledger.md), COST-02), over R2DBC with Flyway at startup. Routes are a later item. `gateway-app` needs Postgres to start, in `local` too.
- Built on the Redis edge: one bucket per limited team, `llmgw:rl:{<team id>}`, and one entry per cached reply of a team with the cache on, `llmgw:cache:v1:{<team id>}:<digest>` (CACHE-01), over a Lettuce connection each per replica (RL-01). `gateway-app` starts and serves without Redis; it then enforces no limits and every cache lookup is a miss (ADR-008, ADR-026, ADR-027). The limits and the cache lifetime themselves are in Postgres. Redis runs with `allkeys-lru`.
- `/v1/*` and `/admin/v1` are authenticated by `AuthWebFilter`, with a team key and the admin key (GW-04). The modules are in [container-modules](container-modules.md).
- Built on the OTLP edge: traces from `gateway-app`, over HTTP (OBS-01). Its metrics are OBS-02's. The agent runtime's edge is planned (AGT-08); a call that carries `traceparent` is a trace of its own with a link to the caller's span (ADR-023).
- In development all infrastructure runs from `deploy/compose.yaml` on loopback ports (CLAUDE.md); the apps and the mock run on the host (FND-02).
- Usage events go from a bounded queue in each `gateway-app` replica to the ledger, with no broker (ADR-010). Nothing uses the Redpanda service of the local stack; FND-08 asks whether to remove it.
- The semantic-cache vector store (ADR-009) is open; the diagram changes when CACHE-02 settles it.
