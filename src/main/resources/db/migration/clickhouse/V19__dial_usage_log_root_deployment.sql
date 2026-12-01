-- Deployment or route the client called in the request; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS root_deployment LowCardinality(Nullable(String));
