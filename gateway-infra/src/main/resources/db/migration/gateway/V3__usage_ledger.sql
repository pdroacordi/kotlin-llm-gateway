-- Append-only: one row per provider call that was billed or may have been. Money is pico-USD.
CREATE TABLE usage_ledger (
    request_id              uuid        NOT NULL,
    call_index              smallint    NOT NULL,
    team_id                 uuid        NOT NULL,
    operation               text        NOT NULL,
    outcome                 text        NOT NULL,
    deployment              text        NOT NULL,
    provider                text        NOT NULL,
    model                   text        NOT NULL,
    response_model          text,
    -- Null together when nobody knows the usage.
    service_tier            text,
    usage_estimated         boolean,
    input_tokens            bigint,
    output_tokens           bigint,
    -- Subsets of input_tokens. cache_write_long_tokens is null when the provider gave no split.
    cached_input_tokens     bigint,
    cache_write_tokens      bigint,
    cache_write_long_tokens bigint,
    audio_tokens            bigint,
    cost                    bigint,
    price_id                uuid,
    unpriced_reason         text,
    requested_at            timestamptz NOT NULL,
    ended_at                timestamptz NOT NULL,
    PRIMARY KEY (request_id, call_index),
    CONSTRAINT usage_ledger_cost_or_reason CHECK ((cost IS NULL) <> (unpriced_reason IS NULL)),
    CONSTRAINT usage_ledger_cost_needs_usage CHECK (cost IS NULL OR (input_tokens IS NOT NULL AND output_tokens IS NOT NULL)),
    CONSTRAINT usage_ledger_not_negative CHECK (
        call_index >= 0 AND input_tokens >= 0 AND output_tokens >= 0 AND cached_input_tokens >= 0
        AND cache_write_tokens >= 0 AND cache_write_long_tokens >= 0 AND audio_tokens >= 0 AND cost >= 0
    )
);
