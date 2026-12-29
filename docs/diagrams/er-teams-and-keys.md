# Data model: teams and keys

Updated: 2026-12-29 (built, GW-04; RL-01 the limits; CACHE-01 the cache lifetime)

```mermaid
erDiagram
    teams ||--o{ team_keys : owns
    teams {
        uuid id PK "UUIDv7, from core"
        text name UK
        timestamptz created_at
        integer requests_per_minute "null: the gateway's default"
        bigint tokens_per_minute "null: the gateway's default"
        integer response_cache_ttl_seconds "null: cache off"
    }
    team_keys {
        uuid id PK "UUIDv7, from core"
        uuid team_id FK
        text name "unique per team among unrevoked keys"
        bytea digest UK "HMAC-SHA-256, 32 bytes"
        smallint secret_version
        text hint "first 10 characters"
        timestamptz created_at
        timestamptz expires_at "null: never"
        timestamptz revoked_at "null: active"
    }
```

- From `V1__teams_and_keys.sql`; the two limits from `V4__team_rate_limits.sql`, the cache lifetime from `V5__team_response_cache.sql`. `flyway_schema_history` is left out.
- Rows are never deleted. IDs, times and digests come from core; the database generates nothing.
- `team_keys_digest_key` serves the hot-path lookup, `team_keys_team_name_active` is the partial unique index on `(team_id, name) WHERE revoked_at IS NULL`, and `team_keys_team_id_id` serves keyset listing.
- `teams_requests_per_minute_range` allows 1 to 1 000 000 and `teams_tokens_per_minute_range` 1 to 1 000 000 000; null passes. `teams_response_cache_ttl_range` allows 1 to 86 400 s; null is off, and there is no default. All three are read as one snapshot ([rate-limiting](../knowledge/systems/rate-limiting.md), [caching](../knowledge/systems/caching.md)); what is in use and what is cached is in Redis, not here.
- `secret_version` is written; reading two versions is GW-12.
