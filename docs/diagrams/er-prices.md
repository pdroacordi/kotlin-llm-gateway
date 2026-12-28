# Data model: prices

Updated: 2026-12-28 (built, COST-01)

```mermaid
erDiagram
    model_prices {
        uuid id PK "UUIDv7, from core"
        text provider
        text model "the exact name clients send"
        text service_tier "the tier served, default standard"
        bigint above_input_tokens "0: every call"
        timestamptz effective_from
        bigint input_rate "pico-USD per token"
        bigint output_rate "pico-USD per token"
        bigint cache_read_rate "null: unknown"
        bigint cache_write_rate "null: unknown"
        bigint cache_write_long_rate "null: unknown"
        timestamptz created_at
    }
```

- From `V2__model_prices.sql`. No relation to `teams`: prices are the same for every team.
- Append-only: a correction or a new price is a new row. The code enforces it, not the database.
- `CHECK` `model_prices_not_negative` covers the threshold and the five rates; a null rate passes.
- The primary key is the only index. It serves the keyset list; lookups run on the in-memory `PriceCatalog` ([cost](../knowledge/systems/cost.md)).
- Among rows of one provider, model, tier and threshold, the latest `effective_from` not after the request applies, and equal starts go to the greater `id`.
