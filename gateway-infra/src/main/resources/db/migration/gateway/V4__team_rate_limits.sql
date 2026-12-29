-- Null: the gateway's default. The ranges are those of RequestsPerMinute and TokensPerMinute.
ALTER TABLE teams
    ADD COLUMN requests_per_minute integer,
    ADD COLUMN tokens_per_minute   bigint,
    ADD CONSTRAINT teams_requests_per_minute_range CHECK (requests_per_minute BETWEEN 1 AND 1000000),
    ADD CONSTRAINT teams_tokens_per_minute_range CHECK (tokens_per_minute BETWEEN 1 AND 1000000000);
