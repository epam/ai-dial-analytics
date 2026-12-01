-- Upstream id of the request; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS response_upstream_id LowCardinality(Nullable(String));
