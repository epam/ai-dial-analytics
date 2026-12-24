# pull-pipeline Specification

## Purpose

The `pull` pipeline kind: a declared copy of a JSON snapshot from an approved external source into one table, with or
without history. The Enrichment Runner fetches the snapshot on the pipeline's cron; ADAS validates it, compares it with
the table and writes the difference. The registry object is in [pipeline-registry](../pipeline-registry/spec.md), and the
list of approved sources in [instance-settings](../instance-settings/spec.md).

## Requirements

### Requirement: Pull declaration

A `pull` pipeline SHALL be declared with `trigger`, `source`, `columns`, `write` and optionally `guards`:

- `source`: `connection`, `path`, `records`, and optionally `expect`, `as_of` (`field`, `max_age`) and `confirm_after`
  (default `90s`);
- `columns`: a list of `{column, source}`, a target column and the member of a record it is copied from;
- `write`: `mode` (`history` or `latest`), `key` (a list of target columns) and, for `history`, optionally `changed_at`;
- `guards`: `max_closed_percent` (0 to 100, default `20`) and `allow_empty` (default `false`).

`records`, `as_of.field`, the `expect` names, `changed_at` and each column's `source` SHALL be member names joined by
dots. Durations SHALL be a whole number followed by `s`, `m` or `h`. Both projections SHALL serve the declaration, and
`view=compiled` SHALL also fill in the defaults.

#### Scenario: A declaration reads back as written

- **WHEN** a `pull` pipeline is registered with `source`, `columns` and `write` and no `guards`
- **THEN** `GET /v1/pipelines/{name}` returns those members as sent and no `guards`, and with `view=compiled` it also
  returns `guards` `{"max_closed_percent": 20, "allow_empty": false}` and `source.confirm_after` `90s`

#### Scenario: A malformed duration is refused on a draft too

- **WHEN** a disabled `pull` pipeline is saved with `source.as_of.max_age` `"3 minutes"`
- **THEN** the response is `422` `pipeline_validation_failed` naming `source.as_of.max_age`, and nothing is stored

### Requirement: Members of another kind are refused

A `pull` declaration carrying `inputs`, `filter`, `group_by`, `measures`, `sql`, `transform` or `advanced`, and a
declaration of another kind carrying `source`, `columns`, `write` or `guards`, SHALL be refused with `422`
`pipeline_validation_failed` naming the member. A `pull` trigger SHALL be `schedule`; an omitted `trigger.kind` SHALL mean
`schedule`. Both rules SHALL hold on every write, armed or not.

#### Scenario: A filter on a pull pipeline

- **WHEN** `POST /v1/pipelines` registers `kind: pull` with a `filter`
- **THEN** the response is `422` `pipeline_validation_failed` naming `filter`, and nothing is stored

#### Scenario: A source on an aggregate pipeline

- **WHEN** `POST /v1/pipelines` registers `kind: aggregate` with `source.path`
- **THEN** the response is `422` `pipeline_validation_failed` naming `source.path`

#### Scenario: A group trigger

- **WHEN** a `pull` pipeline is saved with `trigger.kind` `group`
- **THEN** the response is `422` `pipeline_validation_failed` naming `trigger.kind`

### Requirement: Arming a pull pipeline

Arming SHALL be refused with `422` `pipeline_validation_failed` unless all of these hold:

- the cron, `source.connection`, `source.path`, `source.records`, `columns`, `write.mode` and `write.key` are declared;
- the setting `pull-sources` lists the connection and path;
- the target is an `ACTIVE`, unpartitioned `source` table written `upsert_by_key`, without a TTL;
- every target column is either mapped once or filled by ADAS, no mapped column is of type `object`, and every key column
  is mapped and is not an `array` or `map`;
- for `latest`, the target's `ordering_key` equals `write.key` and there is no `changed_at`;
- for `history`, the `ordering_key` is `write.key` followed by `valid_from`, and the target has the unmapped columns
  `valid_from` (`timestamp`, not nullable), `valid_to` (`timestamp`, nullable) and `valid_from_source` (`string`, or an
  `enum` holding `source` and `observed`, not nullable).

A `system` target SHALL be refused with `409` `table_is_system`. A pipeline SHALL be registered disabled, and
`enabled: true` on registration SHALL be refused naming the dry run.

#### Scenario: A source that is not allowed

- **WHEN** a complete `pull` pipeline is enabled and `pull-sources` does not list its connection and path
- **THEN** the response is `422` `pipeline_validation_failed` naming `pull-sources`, and the pipeline stays disabled

#### Scenario: An unmapped target column

- **WHEN** the target has a column `note` that the declaration does not map
- **THEN** enabling the pipeline is `422` `pipeline_validation_failed` naming `note`

#### Scenario: A history target keyed without valid_from

- **WHEN** a `history` pipeline with key `[id, origin]` names a target ordered by `(id, origin)`
- **THEN** enabling the pipeline is `422` `pipeline_validation_failed` naming `ordering_key`

#### Scenario: A partitioned target

- **WHEN** the target is partitioned by a column
- **THEN** enabling the pipeline is `422` `pipeline_validation_failed` naming the partitioning

### Requirement: An enabled pull pipeline cannot be re-declared

A declaration patch of an enabled `pull` pipeline SHALL be refused with `409` `pipeline_conflict`. Disabling, changing and
enabling it again SHALL keep the target's rows, and the next run SHALL compare with them.

#### Scenario: Changing the cron of an enabled pipeline

- **WHEN** `PATCH /v1/pipelines/{name}` carries a new declaration for an enabled `pull` pipeline
- **THEN** the response is `409` `pipeline_conflict`, and the stored declaration is unchanged

#### Scenario: A column added later

- **GIVEN** a `history` pipeline that has run, then was disabled, given one more mapped column and enabled
- **WHEN** the next two runs show the new column's values
- **THEN** each record whose value is not null gets one new version with `valid_from_source` `observed`

### Requirement: ADAS neither fetches nor schedules

ADAS SHALL NOT call the source, and SHALL NOT run a `pull` pipeline on its own schedule. `POST
/v1/pipelines/{name}/preview`, `/refresh`, `/scan`, `/group-rows`, `/materialize`, `/rows` and `/trial-input` SHALL refuse
a `pull` pipeline with `422` `pipeline_validation_failed`. The message of `/preview` and `/refresh` SHALL name the Runner.

#### Scenario: Preview of a pull pipeline

- **WHEN** `POST /v1/pipelines/{name}/preview` is called for a `pull` pipeline
- **THEN** the response is `422` `pipeline_validation_failed`, and the message says that the Enrichment Runner does the
  dry run

### Requirement: Snapshot request

`POST /v1/pipelines/{name}/snapshot` SHALL accept `{generation, document, confirm_digest, approve_held}`. `generation` and
`document` SHALL be required: the declaration the caller fetched under, and the source's response body as one JSON object.
`confirm_digest` and `approve_held` SHALL be optional. A missing required member, a `document` that is not an object, or
`approve_held: true` without `confirm_digest` SHALL be `400` `bad_request`. A number in `document` SHALL keep all its
digits.

#### Scenario: Members of the document are not checked

- **WHEN** the document carries members that the declaration does not name, at its top level and inside a record
- **THEN** they are ignored, and the run goes on

#### Scenario: A long decimal

- **WHEN** a record has `"month": 1234567890123456.123456` mapped to a `decimal` column
- **THEN** the stored value is `1234567890123456.123456`

#### Scenario: Approval without a digest

- **WHEN** the request carries `approve_held: true` and no `confirm_digest`
- **THEN** the response is `400` `bad_request`, and nothing is written

### Requirement: Snapshot checks and their order

The endpoint SHALL check, in this order, and write nothing on a refusal:

1. the contract version (see [enrichment-runtime](../enrichment-runtime/spec.md));
2. the body's size against `pull.max-request-bytes`: `413` `payload_too_large`;
3. the pipeline exists: `404` `unknown_pipeline`;
4. the caller holds `TABLE_WRITE` on the target: `403` `pipeline_access_denied`; and `REGISTRY_ADMIN` when `approve_held` is
   true: `403` `forbidden`;
5. the kind is `pull`: `422` `pipeline_validation_failed`;
6. the pipeline is enabled: `409` `pipeline_conflict`;
7. `generation` is the stored one: `409` `pull_declaration_changed`;
8. no other run of this pipeline is in progress, on any instance: `409` `pull_in_progress`;
9. the declaration still passes the arming rules: `422` `pipeline_validation_failed`;
10. the snapshot itself, as the next requirements state.

#### Scenario: The caller lacks the write grant

- **WHEN** a caller without `TABLE_WRITE` on the target posts a snapshot
- **THEN** the response is `403` `pipeline_access_denied`

#### Scenario: A disabled pipeline

- **WHEN** a snapshot is posted for a disabled pipeline
- **THEN** the response is `409` `pipeline_conflict`, and nothing is written

#### Scenario: Fetched under an older declaration

- **WHEN** the pipeline is at generation 5 and the request carries `generation` 4
- **THEN** the response is `409` `pull_declaration_changed`

#### Scenario: Two overlapping runs

- **WHEN** a snapshot is posted while another instance is comparing one for the same pipeline
- **THEN** the second answers `409` `pull_in_progress` without waiting, and the first completes

#### Scenario: The target changed after arming

- **GIVEN** an enabled pipeline whose target was given one more column
- **WHEN** a snapshot is posted
- **THEN** the response is `422` `pipeline_validation_failed` naming that column

### Requirement: Snapshot format and age

Each `source.expect` member SHALL equal the document's value, otherwise the run SHALL be refused with `422`
`snapshot_format_unsupported`. With `source.as_of`, the document's time SHALL be no more than `max_age` from the current time
in either direction, otherwise the run SHALL be refused with `422` `snapshot_stale`. An absent, `null` or unreadable
`as_of` time SHALL be `422` `snapshot_invalid`.

#### Scenario: Another format version

- **WHEN** the declaration expects `{"formatVersion": 1}` and the document has `formatVersion` `2`, or none
- **THEN** the response is `422` `snapshot_format_unsupported` naming `formatVersion`

#### Scenario: A stale instance

- **WHEN** `max_age` is `3m` and the document's `as_of` time is 10 minutes old
- **THEN** the response is `422` `snapshot_stale`, and nothing is written

### Requirement: Record validation

The run SHALL be refused whole, with `422` `snapshot_invalid`, when `source.records` is absent or not an array, or when any
record is not an object, lacks a mapped member or `changed_at`, has a value its column cannot hold, or repeats a key of
another record. Text that is not valid Unicode (half of a surrogate pair) is a value no column holds. An explicit `null`
SHALL be accepted for a nullable column and for `changed_at` only; a member below an explicit `null` SHALL read as
`null`. Types and ranges SHALL follow "Write rows into a materialized table" of
[table-management](../table-management/spec.md). More records than `pull.max-records` SHALL be `413`
`payload_too_large`.

#### Scenario: A member is missing

- **WHEN** the third record has no `limits.month` and the column `limit_month` is nullable
- **THEN** the response is `422` `snapshot_invalid` naming record 3 and `limits.month`, and nothing is written

#### Scenario: An explicit null

- **WHEN** a record has `"limits": {"day": null, "month": 200}`
- **THEN** its `limit_day` is stored as null

#### Scenario: One amount is too large

- **WHEN** one of 200 records has an amount of `1e30` for a `decimal` column
- **THEN** the response is `422` `snapshot_invalid` naming the record and the column, and none of the 200 is written

#### Scenario: Text with half of a surrogate pair

- **WHEN** a record has the text `"a\ud800"` for a `string` column
- **THEN** the response is `422` `snapshot_invalid` naming the record and the column, and nothing is written

#### Scenario: A repeated key

- **WHEN** two records have the same `id` and `origin`, the declared key
- **THEN** the response is `422` `snapshot_invalid` naming both record numbers

#### Scenario: Too many records

- **WHEN** `pull.max-records` is 50000 and the snapshot has 50001 records
- **THEN** the response is `413` `payload_too_large`, and nothing is written

### Requirement: Snapshot values stay out of errors and logs

No error response, log line, metric, `last_error` or non-sensitive `pull_runs` column of a `pull` run SHALL contain a value
from the document. A message SHALL name the record by its position in the array, the member, the column and the rule.

#### Scenario: A rejected value is not quoted

- **WHEN** a record has the text `secret-policy-name` where an `integer` column is mapped
- **THEN** the response, the logs and the pipeline's `last_error` name the record's position, the column and its type,
  and none of them contains `secret-policy-name`

### Requirement: What counts as a change

ADAS SHALL compare the snapshot with the target's current rows by key. A record SHALL be **added** when its key has no
current row, **changed** when a mapped column differs, and, in `history` mode, **removed** when a current row's key is not
in the snapshot. A mapped column whose source is `changed_at` SHALL NOT count as a difference. Values SHALL be compared as
the column stores them.

#### Scenario: Only the edit time moved

- **WHEN** a record's `updatedAt`, declared as `changed_at`, is later and every other mapped value is the same
- **THEN** the outcome is `unchanged`, and no row is written

#### Scenario: The same number written differently

- **WHEN** the stored amount is `200` and the record has `200.00`
- **THEN** the record is not changed

### Requirement: A change is written after a second fetch confirms it

A run without `confirm_digest` that finds changes SHALL write nothing and answer `outcome` `pending` with a `digest` and
`confirm_after_seconds`. A run with `confirm_digest` SHALL compare again and write only when its own digest is equal.
Otherwise it SHALL write nothing and answer `mismatched`. The digest SHALL cover the declaration's generation and every
change with its new values and edit time, and SHALL NOT depend on the order of records or on times ADAS assigns. A run
that finds no change SHALL answer `unchanged`, with or without a `confirm_digest`.

#### Scenario: Confirmed change

- **GIVEN** a post that answered `pending` with digest `d1`
- **WHEN** a second fetch shows the same change and is posted with `confirm_digest` `d1`
- **THEN** the outcome is `applied`, and `rows_written` is the number of rows inserted

#### Scenario: The second fetch differs

- **WHEN** the second fetch shows one more changed record
- **THEN** the outcome is `mismatched`, nothing is written, and the next post without a digest is `pending` again

#### Scenario: The first fetch came from a lagging instance

- **WHEN** the first fetch showed a change and the second equals the table
- **THEN** the outcome is `unchanged`

#### Scenario: The answer was lost

- **GIVEN** a confirmed run that was applied, whose response the Runner never received
- **WHEN** the Runner posts the same body again
- **THEN** the outcome is `unchanged`, and no row is written

### Requirement: Snapshot response

An accepted run SHALL answer `200` with `outcome`, `counts` (`records`, `open`, `added`, `changed`, `removed`, `deferred`) and
`rows_written`, and with `as_of` when it is declared. `open` SHALL be the number of current rows before the run. `digest`
SHALL be present on `pending`, `applied` and `held`; `confirm_after_seconds` on `pending`; `held_by`, a list of guard names,
on `held`; and `run_id` when a run record was written.

#### Scenario: A pending answer

- **WHEN** a first post finds one added and two changed records among 120, over 119 current rows
- **THEN** the body has `outcome` `pending`, `counts` `{"records": 120, "open": 119, "added": 1, "changed": 2, "removed": 0,
  "deferred": 0}`, `rows_written` 0, a `digest`, `confirm_after_seconds` 90 and no `run_id`

### Requirement: History of a record

In `history` mode a changed record SHALL close its open row, by setting `valid_to`, and add a row with `valid_to` null. A
removed record SHALL close its row at the time ADAS saw it missing. A closed row's `valid_to` SHALL equal the next
version's `valid_from` when a change closed it. If a key has several open rows, the run SHALL keep the one with the latest
`valid_from` and close each other one at the start of the version after it, and this repair SHALL count as a change.

#### Scenario: Edited limit

- **GIVEN** an open row with `limit_month` 200 and `valid_from` `2026-12-01T00:00:00Z`
- **WHEN** a confirmed run shows 300 with `updatedAt` `2026-12-20T10:00:00Z`
- **THEN** the old row has `valid_to` `2026-12-20T10:00:00Z`, and a new row has `limit_month` 300, that time as
  `valid_from`, and `valid_to` null

#### Scenario: Deleted and created again

- **WHEN** a record disappears, a confirmed run closes its row, and it later appears again
- **THEN** the closed row stays, and a new open row is added

#### Scenario: Two open rows after an interrupted write

- **GIVEN** a key with two open rows
- **WHEN** the next two runs show its record unchanged
- **THEN** only the row with the later `valid_from` is open, and the other ends where it starts

### Requirement: Start of a version

`valid_from` SHALL be the record's `changed_at` when it is not null, not in the future, and later than the `valid_from` of the
key's open row, or not earlier than the `valid_to` of its last closed row. `valid_from_source` SHALL then be `source`.
Otherwise `valid_from` SHALL be the time ADAS confirmed the change, later than every earlier version of the key, and
`valid_from_source` SHALL be `observed`.

#### Scenario: First run goes back to the last edit

- **WHEN** the first run on an empty table shows a record with `updatedAt` `2026-03-05T09:00:00Z`
- **THEN** its row has that time as `valid_from` and `valid_from_source` `source`

#### Scenario: No edit time

- **WHEN** a new record has `updatedAt` null
- **THEN** its row has the time of the confirmed run as `valid_from`, and `valid_from_source` `observed`

### Requirement: An older view cannot undo a version

A change to a key that already has a version SHALL be written only when the record's `changed_at` is later than that
version's `valid_from`, or its `valid_to` when it is closed, or when the snapshot's `as_of` is later than the time ADAS wrote
that version. For a removed record only the second condition applies. Any other change SHALL be left out of the run and the
digest, and counted as `deferred`. Without `source.as_of` no change SHALL be deferred. In `latest` mode, a change SHALL be
deferred when `as_of` is not later than the time ADAS wrote the row.

#### Scenario: A lagging instance shows the old value twice

- **GIVEN** a version written at 10:05 for an edit made at 10:00
- **WHEN** a snapshot built at 09:59 shows the value from before the edit
- **THEN** the outcome is `unchanged` with `deferred` 1, and the version stays open

#### Scenario: A restore brings back an older edit time

- **GIVEN** a version with `valid_from` `2026-12-20T10:00:00Z`, written at 10:05
- **WHEN** the source is restored to a state with `updatedAt` `2026-12-01T00:00:00Z`, and two fetches with an `as_of` after
  10:05 show it
- **THEN** the run is `applied`, and the restored version has `valid_from_source` `observed`

#### Scenario: A lagging instance does not list a new record yet

- **WHEN** a snapshot built before ADAS wrote a new record's row does not contain that record
- **THEN** its row stays open, and `deferred` counts it

### Requirement: Latest mode

In `latest` mode a confirmed run SHALL write one row for each added or changed record, replacing the row of its key. It SHALL
NOT remove or mark a row whose key is missing from the snapshot, and `counts.removed` SHALL be 0.

#### Scenario: A window leaves the snapshot

- **WHEN** the oldest window is no longer in the snapshot and one new window is
- **THEN** the new window is added, and the oldest one stays

### Requirement: Guards hold a suspicious change

A confirmed run SHALL write nothing and answer `outcome` `held` when removed records are more than `max_closed_percent` of the
open rows, or when the snapshot is empty, the target has current rows and `allow_empty` is false. A request whose
`confirm_digest` equals its own digest and that carries `approve_held: true` SHALL be written in spite of the guards. An
approval SHALL cover that digest only. An empty snapshot over a target with current rows SHALL need confirmation in `latest`
mode too, although it changes no row: its first post is `pending`, and the confirmed one is `held`.

#### Scenario: Too many records are missing

- **GIVEN** 100 open rows and `max_closed_percent` 20
- **WHEN** a confirmed run shows 21 of them missing
- **THEN** the outcome is `held` with `held_by` `["max_closed_percent"]`, and no row is closed

#### Scenario: Exactly the limit

- **WHEN** 20 of the 100 are missing
- **THEN** the run is `applied`

#### Scenario: Empty snapshot

- **WHEN** a confirmed run has no records and the `latest` target has rows
- **THEN** the outcome is `held` with `held_by` `["allow_empty"]`

#### Scenario: Nothing configured yet

- **WHEN** the snapshot is empty and so is the target
- **THEN** the outcome is `unchanged`

#### Scenario: Approval

- **GIVEN** a run held with digest `d2`
- **WHEN** a `REGISTRY_ADMIN` holder posts a fresh snapshot with `confirm_digest` `d2` and `approve_held: true`, and it shows the
  same change
- **THEN** the outcome is `applied`

#### Scenario: The Runner cannot approve on its own

- **WHEN** a caller holding only `TABLE_WRITE` on the target sends `approve_held: true`
- **THEN** the response is `403` `forbidden`, and nothing is written

#### Scenario: The change is no longer the approved one

- **WHEN** an approval for `d2` arrives and the snapshot now shows one more missing record
- **THEN** the outcome is `mismatched`, and nothing is written

### Requirement: A run is written whole

All rows of a run SHALL be written in one insert that becomes visible at once, and the run record after it. A run interrupted
at any point SHALL leave a table that the next runs bring to the same state as if it had not been interrupted. When
ClickHouse is unavailable the response SHALL be `503` `clickhouse_unavailable`.

#### Scenario: Interrupted before the insert

- **WHEN** the service stops after comparing a confirmed run and before the insert
- **THEN** the table is unchanged, and the next two runs apply the change

#### Scenario: Interrupted before the run record

- **WHEN** the rows are inserted and writing the run record fails
- **THEN** the response is `503` `clickhouse_unavailable`, and the next run is `unchanged` and writes its own record

#### Scenario: A run at the limit

- **WHEN** a confirmed run changes 50000 records in `history` mode
- **THEN** 100000 rows are written, and no query sees only a part of them

### Requirement: Dry run

`POST /v1/pipelines/{name}/snapshot/preview` SHALL take `{generation, document}` and answer what a confirmed run would do:
`outcome` (`unchanged`, `pending`, or `held` with `held_by`), `digest`, `counts` and up to 100 `changes`. Each change SHALL
carry `op` (`add`, `change` or `remove`), `key`, and the `before` and `after` values of the columns that differ. It SHALL
write nothing, no run record included, and SHALL serve a disabled pipeline. It SHALL require the contract version,
`REGISTRY_ADMIN`, and `TABLE_READ` and `TABLE_WRITE` on the target (`403` `pipeline_access_denied`).

#### Scenario: Dry run of a disabled pipeline

- **WHEN** an administrator posts a snapshot with two new records for a disabled, complete pipeline
- **THEN** the response has `outcome` `pending`, `counts.added` 2 and two `changes` with `op` `add`, and the table and
  `pull_runs` are unchanged

#### Scenario: A declaration that would not arm

- **WHEN** the pipeline's source is not listed in `pull-sources`
- **THEN** the response is `422` `pipeline_validation_failed`, as arming would answer

#### Scenario: Hidden columns

- **WHEN** the caller may not see a `sensitive` column that differs
- **THEN** that column is left out of `changes` and named in `hidden_columns`

#### Scenario: A row-confined caller

- **WHEN** a row policy confines the caller on the target
- **THEN** the response is `403` `row_policy_confined`

### Requirement: Run records

ADAS SHALL provide a `system` source table `pull_runs`, kept for one year, with one row per run that ended `applied`,
`unchanged` or `held`: `run_id`, `pipeline`, `target`, `generation`, `outcome`, `started_at`, `finished_at`, `as_of`,
`records`, `open_rows`, `added`, `changed`, `removed`, `deferred`, `rows_written`, `held_by`, `digest` and `approved_by`, the
principal that approved a held run. `digest` and `approved_by` SHALL be `sensitive`. A `pending`, `mismatched` or refused run
SHALL write no row.

#### Scenario: Age of the data

- **WHEN** a dashboard reads the latest `finished_at` of a pipeline's `applied` and `unchanged` rows
- **THEN** it is the last time the table was known to match the source

#### Scenario: A held run

- **WHEN** a run is held
- **THEN** `pull_runs` has a row with `outcome` `held`, the guard in `held_by`, and `rows_written` 0

#### Scenario: The table is not provisioned

- **WHEN** ClickHouse migrations are off and `pull_runs` does not exist
- **THEN** a snapshot is refused with `503` `clickhouse_unavailable` before any row is written, and startup is not affected

### Requirement: State of a pull pipeline

`state` of a `pull` pipeline SHALL carry `last_run_at`, `last_completed_at` and `last_error`. An `applied` or `unchanged` run
SHALL set both times and clear the error. A `held` run, and a run refused after its generation was accepted, except with
`pull_in_progress`, SHALL set `last_run_at` and the error. `pending` and `mismatched` SHALL change nothing. Cursor and
next-run members SHALL be absent.

#### Scenario: A refused snapshot is visible

- **WHEN** a snapshot is refused as `snapshot_stale`
- **THEN** `GET /v1/pipelines/{name}` reports the refusal in `state.last_error`, and `last_completed_at` is unchanged

#### Scenario: Recovery

- **WHEN** the next run is `unchanged`
- **THEN** `state.last_error` is absent, and `last_completed_at` has moved

### Requirement: Pull metrics

The service SHALL publish the gauge `pull.staleness.seconds` per enabled `pull` pipeline: the time since the later of its
`last_completed_at` and its last registry change. It SHALL be derived from stored state, so that it climbs without any call,
survives a restart and agrees between instances. It SHALL be dropped when the pipeline is disabled or deleted. The
service SHALL also count runs by `outcome` and refusals by error code, per pipeline. The operator documentation SHALL
give an alert rule on the gauge.

#### Scenario: The Runner is stopped

- **WHEN** no snapshot arrives for an hour and the service restarts in between
- **THEN** `pull.staleness.seconds` reports at least 3600

#### Scenario: A source that answers with errors

- **WHEN** every snapshot is refused as `snapshot_invalid`
- **THEN** the gauge keeps climbing, and the refusal counter for `snapshot_invalid` moves

#### Scenario: A disabled pipeline

- **WHEN** a `pull` pipeline is disabled
- **THEN** its gauge is removed

### Requirement: Audit of pull pipelines

A `pull` pipeline's declaration and `enabled` flag SHALL be recorded in the audit trail as those of any pipeline (see
[audit-trail](../audit-trail/spec.md)). Its runs and its runtime state SHALL NOT be recorded there.

#### Scenario: A changed key mapping

- **WHEN** the `columns` of a disabled `pull` pipeline are changed
- **THEN** the feed has an `Update` of that pipeline, and the revision read returns the previous `columns`

#### Scenario: A run

- **WHEN** a run is applied
- **THEN** no activity is recorded
