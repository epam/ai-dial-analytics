-- API key and its uid, router pick and cache writes per TTL of a call; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS api_key_id LowCardinality(Nullable(String)),
    ADD COLUMN IF NOT EXISTS selection_router LowCardinality(Nullable(String)),
    ADD COLUMN IF NOT EXISTS selection_attempt Nullable(Int64),
    ADD COLUMN IF NOT EXISTS cache_creation_tokens_by_ttl JSON,
    ADD COLUMN IF NOT EXISTS api_key_uid LowCardinality(Nullable(String));
