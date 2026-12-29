-- Null: the response cache is off for the team. The range is CacheTtl's.
ALTER TABLE teams
    ADD COLUMN response_cache_ttl_seconds integer,
    ADD CONSTRAINT teams_response_cache_ttl_range CHECK (response_cache_ttl_seconds BETWEEN 1 AND 86400);
