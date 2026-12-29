# Request pipeline: chat completion

Updated: 2026-12-28 (target design; GW-01 to GW-04 built the first slice, OBS-01 its spans, COST-02 its cost and usage event, RL-01 its rate limits)

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant API as gateway-app
    participant A as AuthWebFilter
    participant T as TeamAuthenticator
    participant S as TeamStorePort
    participant RL as RateLimiterPort
    participant G as GuardrailPort
    participant K as ResponseCachePort
    participant R as Router
    participant P as RoutingChatModelPort
    participant D as OpenAiChatAdapter or AnthropicChatAdapter
    participant M as CallMeter
    participant U as BufferedUsageSink
    participant L as UsageLedgerPort
    participant B as BufferedTokenCharges

    C->>API: POST /v1/chat/completions
    API->>API: assign x-request-id (UUIDv7), validate x-client-request-id
    API->>A: withContext(RequestContext + MDC)
    A->>T: authenticate(Authorization values)
    T->>S: findKey(digest), Caffeine first
    S-->>T: KeyCredential, null or Failed
    alt missing, unknown, revoked or expired
        T-->>A: Rejected
        A-->>C: 401 missing_api_key or invalid_api_key
    else store unavailable, key not cached
        T-->>A: Rejected
        A-->>C: 503 team_store_unavailable
    end
    T-->>A: Authenticated(team)
    A-->>API: withContext(TeamContext + MDC teamId)
    opt the team has a limit
        API->>RL: admit(team, limits), body not read yet
        alt no request or no token left
            RL-->>API: Refused
            API-->>C: 429 rate_limit_exceeded, retry-after, x-ratelimit-*
        else room
            RL-->>API: Admitted, one request taken
        else no answer within 100 ms
            RL-->>API: Unchecked, the call goes on
        end
    end
    Note over API,RL: planned (RL-02): reserve estimated tokens after the parse
    API->>G: input rules (redact PII, injection check)
    alt blocked
        G-->>API: GuardrailBlocked
        API-->>C: 400 guardrail error
    end
    API->>K: lookup(key computed after redaction)
    alt exact or semantic hit
        K-->>API: cached response
    else miss
        API->>R: route(request, deployment health, budget state)
        R-->>API: deployment + fallback chain
        API->>P: complete or stream
        P->>D: by deployment.provider
        alt member the adapter cannot honour
            D-->>API: UnsupportedByProvider
            API-->>C: 400, no upstream call
        end
        opt fails before the first byte
            API->>P: next deployment in the chain
        end
        D-->>API: response + usage
        API->>M: answered, failed or streamed
        M->>U: record(UsageEvent), once per provider call
        M->>B: record(the same event)
        M-->>API: CallCost
        API->>G: output rules
        API->>K: store (cacheable and allowed only)
    end
    API-->>C: 200 or SSE stream + x-gateway-* and x-ratelimit-* headers
    Note over U,B: outside the request
    U->>L: append(up to 500 events), retried while Postgres is away
    B->>RL: charge(team, tokens), sent once, never retried
```

- Every error in the diagram (401, 503, 429, 400 guardrail, 400 unsupported member) is written by the one mapper, `GatewayErrorWebExceptionHandler`, as the OpenAI envelope and carries `x-request-id` (FND-04).
- Auth precedes routing and the body is never read before it, so a rejected request costs no buffering, and an unauthenticated 404, 405 or preflight under `/v1` is a 401 (ADR-GW-04-003).
- Rate limiting runs next, in `RateLimitWebFilter`, so a refused request costs one Redis round trip and no body read (ADR-RL-01-004). A bad body and an unknown path count as requests. It fails open: `Unchecked` replies have no `x-ratelimit-*` header ([rate-limiting](../knowledge/systems/rate-limiting.md)).
- Input guardrails run before the cache: the key is computed on the redacted prompt, and a prompt blocked today is not served from a cache filled before the rule existed.
- On a stream, output rules scan a sliding window (GRD-05), and the usage event and the token charge happen when the stream ends or the client disconnects. The event is recorded before the span ends. A stream is cold: the provider call starts when the body is subscribed, and a failure before the first chunk is still an error status.
- Spans (OBS-01): `ServerSpanDecorator` opens the server span before the first step and ends it on the response's last signal. Its children are `auth`, around `authenticate`, `rate_limit`, around `admit` for a team that has a limit, and `chat {model}`, around the port call and on a stream until the flow ends. Resolving, writing and the charge have none; guardrails and cache each add theirs with their item.
- `CallMeter` prices the call at the request's arrival with no I/O. A non-stream reply has the cost in `x-gateway-cost-usd`; a stream that asked for usage has it in `llmgw.cost_usd` on the usage chunk. A refused call records nothing; a cancelled or timed-out one records an event with no tokens ([cost](../knowledge/systems/cost.md)). The ledger is `PostgresUsageLedger` ([er-usage-ledger](er-usage-ledger.md)).
- Built by GW-01 to GW-04, COST-02 and RL-01: request ID, auth, the request and token limits, `ModelResolver`, `RoutingChatModelPort` over both adapters, `complete` and `stream` with the team on `ChatCall`, the reply, SSE with commit at the first frame, the cost and the usage event. Guardrails and cache are later items. Until RTE-01 `PrefixModelResolver` stands in for the router and there is no fallback chain.
- The Anthropic branch of a stream is in [sequence-anthropic-stream](sequence-anthropic-stream.md).
