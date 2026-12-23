-- Admits the pull pipeline kind and registers pull_runs (clickhouse/V25); see openspec/specs/pull-pipeline/spec.md.
ALTER TABLE pipeline DROP CONSTRAINT pipeline_kind_check;
ALTER TABLE pipeline ADD CONSTRAINT pipeline_kind_check CHECK (kind IN ('AGGREGATE', 'ENRICH', 'PULL'));

ALTER TABLE pipeline DROP CONSTRAINT pipeline_input_required_unless_enrich;
ALTER TABLE pipeline ADD CONSTRAINT pipeline_input_required_unless_enrich
    CHECK (NOT enabled OR input_table IS NOT NULL OR kind IN ('ENRICH', 'PULL'));

ALTER TABLE pipeline DROP CONSTRAINT pipeline_armed_is_complete;
ALTER TABLE pipeline ADD CONSTRAINT pipeline_armed_is_complete
    CHECK (NOT enabled OR (trigger_kind IS NOT NULL AND (kind IN ('ENRICH', 'PULL') OR input_table IS NOT NULL)));

ALTER TABLE pipeline ADD CONSTRAINT pipeline_pull_is_scheduled CHECK (kind <> 'PULL' OR trigger_kind = 'SCHEDULE');

ALTER TABLE pipeline ADD COLUMN last_completed_at TIMESTAMPTZ;

ALTER TABLE instance_setting DROP CONSTRAINT instance_setting_name_check;
ALTER TABLE instance_setting ADD CONSTRAINT instance_setting_name_check
    CHECK (name IN ('sessions-source', 'app-routes', 'pull-sources'));

INSERT INTO table_definition (name, description, type, status, partition_column, partition_granularity, ordering_key,
                              write_mode, ttl_column, ttl_interval, ttl_unit, system)
VALUES ('pull_runs', 'One row per completed run of a pull pipeline: applied, unchanged or held.', 'SOURCE', 'ACTIVE',
        'started_at', 'MONTH', '{pipeline,started_at,run_id}', 'APPEND', 'started_at', 1, 'YEAR', TRUE);

INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description, display_name, sensitive, ordinal)
VALUES
    ('pull_runs', 'run_id', 'run_id', 'string', NULL, FALSE, 'Identifier of the run.', 'Run', FALSE, 0),
    ('pull_runs', 'pipeline', 'pipeline', 'string', NULL, FALSE, 'Name of the pull pipeline.', 'Pipeline', FALSE, 1),
    ('pull_runs', 'target', 'target', 'string', NULL, FALSE, 'Table the pipeline writes.', 'Target', FALSE, 2),
    ('pull_runs', 'generation', 'generation', 'integer', NULL, FALSE, 'Revision of the declaration the run used.', 'Generation', FALSE, 3),
    ('pull_runs', 'outcome', 'outcome', 'string', NULL, FALSE,
     'applied (the change was written), unchanged (the table already matched the source) or held (a guard stopped the change).',
     'Outcome', FALSE, 4),
    ('pull_runs', 'started_at', 'started_at', 'timestamp', NULL, FALSE, 'When the run started.', 'Started', FALSE, 5),
    ('pull_runs', 'finished_at', 'finished_at', 'timestamp', NULL, FALSE,
     'When the run finished. The latest value over applied and unchanged runs is the last time the table matched its source.',
     'Finished', FALSE, 6),
    ('pull_runs', 'as_of', 'as_of', 'timestamp', NULL, TRUE,
     'The time the source reports for its snapshot. NULL when the pipeline declares none.', 'As of', FALSE, 7),
    ('pull_runs', 'records', 'records', 'integer', NULL, FALSE, 'Records in the snapshot.', 'Records', FALSE, 8),
    ('pull_runs', 'open_rows', 'open_rows', 'integer', NULL, FALSE, 'Current rows of the table before the run.', 'Open rows', FALSE, 9),
    ('pull_runs', 'added', 'added', 'integer', NULL, FALSE, 'Records that were new.', 'Added', FALSE, 10),
    ('pull_runs', 'changed', 'changed', 'integer', NULL, FALSE, 'Records whose values differed.', 'Changed', FALSE, 11),
    ('pull_runs', 'removed', 'removed', 'integer', NULL, FALSE, 'Current rows missing from the snapshot.', 'Removed', FALSE, 12),
    ('pull_runs', 'deferred', 'deferred', 'integer', NULL, FALSE,
     'Differences left to a later run, because the snapshot may be older than the row.', 'Deferred', FALSE, 13),
    ('pull_runs', 'rows_written', 'rows_written', 'integer', NULL, FALSE, 'Rows inserted into the table.', 'Rows written', FALSE, 14),
    ('pull_runs', 'held_by', 'held_by', 'array', 'string', FALSE, 'Guards that held the run; empty otherwise.', 'Held by', FALSE, 15),
    ('pull_runs', 'digest', 'digest', 'string', NULL, TRUE, 'Digest of the change. NULL on an unchanged run.', 'Digest', TRUE, 16),
    ('pull_runs', 'approved_by', 'approved_by', 'string', NULL, TRUE, 'Who approved a held change. NULL when nobody had to.',
     'Approved by', TRUE, 17);
