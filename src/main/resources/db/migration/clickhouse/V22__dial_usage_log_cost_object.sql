-- Cost object of the caller that started the call chain; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS cost_object_id LowCardinality(Nullable(String)),
    ADD COLUMN IF NOT EXISTS cost_object_source LowCardinality(Nullable(String));
