# Module graph

Updated: 2026-12-29 (built modules; OBS-01 added `.otel` to `gateway-infra`, COST-01 `.cost` to `gateway-core`, COST-02 `.ledger` to `gateway-infra`, RL-01 `.ratelimit` to `gateway-core` and `.redis` and `.ratelimit` to `gateway-infra`, CACHE-01 `.cache` to `gateway-core` and `gateway-app`; no new edge)

```mermaid
flowchart LR
    app["gateway-app"] --> core["gateway-core"]
    app --> providers["gateway-providers"]
    app --> infra["gateway-infra"]
    providers --> core
    infra --> core
    arch["architecture-tests"] -.->|"scans sources"| app
    support["test-support"] -.->|"integrationTest only"| app
    support -.->|"integrationTest only"| providers
    support -.->|"integrationTest only"| infra
    mock["mock-provider"] -.->|"image for tests"| support
    agentapp["agent-app, planned (AGT-01)"] -.-> agentcore["agent-core, planned (AGT-01)"]
    agentapp -.->|"HTTP"| app
    cli["cli, planned (CLI-01)"] -.->|"HTTP"| app
    cli -.->|"HTTP"| agentapp
```

- A solid arrow is a compile dependency, and it points inward (ADR-005). A dashed one is a test, tool or HTTP relation, or a planned module.
- In `gateway-app`'s `main` only `.config` names `.gateway.infra` (ARCH-12): `TeamStoreConfiguration` the team store, `PriceConfiguration` the price store, `UsageLedgerConfiguration` the usage ledger, its buffered sink and the token charges, `RateLimitConfiguration` and `RedisProperties` the Redis limiter and the token charges, `CacheConfiguration` the Redis response cache and its buffered writes, `TracingConfiguration` and `TracingProperties` the OpenTelemetry adapter.
- `gateway-core`'s `testFixtures` (`InMemoryTeamStore`, `TeamStoreContract`, `TestKeys`, `InMemoryPriceStore`, `PriceStoreContract`, `TestPrices`, `InMemoryUsageLedger`, `UsageLedgerContract`, `RecordingUsageSink`, `InMemoryRateLimiter`, `RateLimiterContract`, `InMemoryResponseCache`, `ResponseCacheContract`) serve the test suites of `gateway-app`, `gateway-providers` and `gateway-infra`; those of `gateway-infra` (`RecordingTracing`) serve `gateway-app`'s.
- `mock-provider` and `test-support` import nothing of ours.
