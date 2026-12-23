-- One row per completed run of a pull pipeline; see openspec/specs/pull-pipeline/spec.md.
CREATE TABLE IF NOT EXISTS pull_runs
(
    run_id       String,
    pipeline     LowCardinality(String),
    target       LowCardinality(String),
    generation   Int64,
    outcome      LowCardinality(String),
    started_at   DateTime64(3, 'UTC'),
    finished_at  DateTime64(3, 'UTC'),
    as_of        Nullable(DateTime64(3, 'UTC')),
    records      Int64,
    open_rows    Int64,
    added        Int64,
    changed      Int64,
    removed      Int64,
    deferred     Int64,
    rows_written Int64,
    held_by      Array(String),
    digest       Nullable(String),
    approved_by  Nullable(String)
)
ENGINE = ReplicatedMergeTree
PARTITION BY toYYYYMM(started_at)
ORDER BY (pipeline, started_at, run_id)
TTL toDateTime(started_at) + INTERVAL 1 YEAR
SETTINGS replicated_deduplication_window = 0, replicated_deduplication_window_for_async_inserts = 0, ttl_only_drop_parts = 1;
