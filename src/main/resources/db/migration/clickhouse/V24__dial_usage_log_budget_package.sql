-- Package through which the deciding budget covers the call; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS budget_package LowCardinality(Nullable(String));
