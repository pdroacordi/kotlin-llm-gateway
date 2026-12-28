-- Append-only: a correction or a new price is a new row. Rates are pico-USD per token (= micro-USD per million tokens).
CREATE TABLE model_prices (
    id                    uuid        PRIMARY KEY,
    provider              text        NOT NULL,
    model                 text        NOT NULL,
    service_tier          text        NOT NULL,
    above_input_tokens    bigint      NOT NULL,
    effective_from        timestamptz NOT NULL,
    input_rate            bigint      NOT NULL,
    output_rate           bigint      NOT NULL,
    cache_read_rate       bigint,
    cache_write_rate      bigint,
    cache_write_long_rate bigint,
    created_at            timestamptz NOT NULL,
    CONSTRAINT model_prices_not_negative CHECK (
        above_input_tokens >= 0 AND input_rate >= 0 AND output_rate >= 0
        AND cache_read_rate >= 0 AND cache_write_rate >= 0 AND cache_write_long_rate >= 0
    )
);
