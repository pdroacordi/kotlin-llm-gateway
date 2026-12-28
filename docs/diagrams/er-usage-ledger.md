# Data model: usage ledger

Updated: 2026-12-28 (built, COST-02)

```mermaid
erDiagram
    usage_ledger {
        uuid request_id PK "UUIDv7, the x-request-id"
        smallint call_index PK "which provider call of the request, from 0"
        uuid team_id "teams.id, no foreign key"
        text operation "chat, embeddings"
        text outcome "answered, failed, cancelled, crashed"
        text deployment
        text provider
        text model "the name sent to the provider"
        text response_model "null: none reported"
        text service_tier "null: usage unknown"
        boolean usage_estimated "null: usage unknown"
        bigint input_tokens "null: usage unknown"
        bigint output_tokens "null: usage unknown"
        bigint cached_input_tokens "part of input_tokens"
        bigint cache_write_tokens "part of input_tokens"
        bigint cache_write_long_tokens "null: no split reported"
        bigint audio_tokens
        bigint cost "pico-USD, null: see unpriced_reason"
        uuid price_id "model_prices.id, no foreign key"
        text unpriced_reason "null: priced"
        timestamptz requested_at "arrival, chose the price"
        timestamptz ended_at
    }
```

- From `V3__usage_ledger.sql`. One row per provider call that was billed or may have been ([ADR-025](../DECISIONS.md#adr-025)).
- Append-only: `PostgresUsageLedger` only inserts, with `ON CONFLICT (request_id, call_index) DO NOTHING`. The code enforces it, not the database.
- `usage_ledger_cost_or_reason`: a cost or a reason, never both and never neither. `usage_ledger_cost_needs_usage`: a cost has input and output tokens. `usage_ledger_not_negative` covers the index, the counts and the cost.
- No foreign keys: a check would add lookups to every insert, and one failure would fail a batch. Rows of [`teams`](er-teams-and-keys.md) and [`model_prices`](er-prices.md) are never deleted.
- The primary key is the only index, and it is in time order: a period is a range of `request_id`. Queries are in [cost](../knowledge/systems/cost.md#reading-the-ledger).
