# Proposal

## Why

ADAS records which budget a call was charged to, but not that budget's limit or expiry, so a dashboard cannot show what
is left or what the limit was when a call was made. DIAL Core holds this data and can serve it as one JSON snapshot, and
no pipeline kind can copy an external snapshot into a table. This change adds one, general enough for a second source.

## What Changes

- New pipeline kind `pull`: a declared copy of a JSON snapshot from an approved source into one table. The Enrichment
  Runner fetches; ADAS validates, compares and writes. `external` stays reserved.
- Two write modes. `history` keeps every version of a record with `valid_from` and `valid_to`; `latest` keeps one row
  per key and never removes one.
- New runner endpoint `POST /v1/pipelines/{name}/snapshot`. The first post of a change writes nothing and returns a
  digest; a second fetch that shows the same change confirms it, and ADAS writes it in one insert.
- New endpoint `POST /v1/pipelines/{name}/snapshot/preview`: a dry run that returns the changes and writes nothing.
- Guards hold a run that would remove too many records, or that is empty. An administrator approves that exact digest.
- New setting `/v1/settings/pull-sources`: the connection and path pairs a pipeline may read. Nothing is allowed by default.
- New system table `pull_runs`: one row per completed or held run, so a dashboard can show how old the data is.
- New metrics, including a staleness gauge that also climbs when the Runner is stopped or the source is unreachable.
- **BREAKING**: the Runner contract version goes from 7 to 8. ADAS and the Enrichment Runner must be released together.
- **BREAKING**: catalog bundles are written as `format_version` 5, which an older ADAS refuses with a clear error.

Not in this change: the Runner's half, the budget tables and their pipelines, the dashboards, and the admin UI.
Pagination, incremental reads, POST sources, joins, scripts and non-JSON sources are not supported.

## Capabilities

### New Capabilities

- `pull-pipeline`: the `pull` declaration and its arming rules, the snapshot endpoint and its dry run, comparison and
  history, confirmation and guards, `pull_runs`, state and metrics.

### Modified Capabilities

- `pipeline-registry`: `pull` becomes an implemented kind, with its own rule for `inputs`.
- `enrichment-runtime`: the contract version becomes 8 and covers the two snapshot endpoints.
- `instance-settings`: the `pull-sources` setting.
- `catalog-export-import`: `pull` pipelines travel in a bundle of version 5; which of their values the target keeps.
- `table-management`: `pull_runs` joins the system tables.
- `clickhouse-replication`: a snapshot run executes on the primary.

## Impact

- API: two new pipeline operations, two new setting operations, and the members `source`, `columns`, `write` and
  `guards` on pipeline requests and reads. New error codes: `pull_in_progress`, `pull_declaration_changed`,
  `snapshot_invalid`, `snapshot_format_unsupported`, `snapshot_stale`, `pull_source_in_use`. `docs/openapi.json` is
  regenerated.
- Database: ClickHouse V25 creates `pull_runs`. PostgreSQL V72 admits the kind and the setting, adds the last completed
  run time, and registers `pull_runs`.
- Configuration: `PULL_MAX_RECORDS` and `PULL_MAX_REQUEST_BYTES`. No new credential in ADAS: the source's URL and key
  live in the Runner.
- Clients: the Runner needs the matching release. A client that treats every pipeline that is not `aggregate` as
  `enrich` mislabels a `pull` one.
- Docs: a new `docs/pull-pipelines.md`, plus `docs/configuration.md` and the upgrade notes.
