# Pull pipelines

A **pull pipeline** keeps a table equal to a list that a REST service returns. On a cron, the Enrichment Runner fetches one
JSON document and posts it to ADAS; ADAS checks it, compares its records with the table and writes only what changed. ADAS
never calls the source itself, and the source's credential stays in the Runner.

Use it for small reference data that has no event stream: budgets, packages, price lists. One document holds the whole
list, at most `PULL_MAX_RECORDS` records (see [Configuration](configuration.md#pull-pipelines)).

Exact rules: [`pull-pipeline`](../openspec/specs/pull-pipeline/spec.md).

## Example: a history of DIAL Core budgets

DIAL Core answers `GET /v1/admin/spending-limits` with every budget in effect. This example keeps each version of a budget
with the time it was valid. The caller needs `TABLE_CREATE`, `TABLE_MODIFY`, `SETTINGS_WRITE` and `REGISTRY_ADMIN`, all of
which `FULL_ADMIN` holds.

### 1. Name the source in the Runner and allow it in ADAS

Configure a connection `dial-core` in the Runner: the base URL and the credential. For this endpoint the credential must be
an API key that DIAL Core's `access.budgetReader.rules` lets read the snapshot. Then list the pair of connection and path
in ADAS, with `PUT /v1/settings/pull-sources`:

```json pull-sources
{
  "sources": [
    { "connection": "dial-core", "path": "v1/admin/spending-limits" }
  ]
}
```

A pipeline whose pair is not listed cannot be enabled, and a pair cannot be removed while an enabled pipeline uses it.

### 2. Create the table

`POST /v1/tables`:

```json table
{ "name": "budget_instances", "type": "source", "write": "upsert_by_key", "description": "Every version of every DIAL Core budget" }
```

`POST /v1/tables/budget_instances/schema`. A `history` table needs the last three columns, and its sort key is the record's
key followed by `valid_from`:

```json schema
{
  "columns": [
    { "source_name": "id", "name": "id", "type": "string", "nullable": false, "sensitive": true },
    { "source_name": "origin", "name": "origin", "type": "string", "nullable": false },
    { "source_name": "cost_object", "name": "cost_object", "type": "string", "nullable": true, "sensitive": true },
    { "source_name": "policy", "name": "policy", "type": "string", "nullable": true },
    { "source_name": "limit_day", "name": "limit_day", "type": "decimal", "nullable": true },
    { "source_name": "limit_month", "name": "limit_month", "type": "decimal", "nullable": true },
    { "source_name": "expires_at", "name": "expires_at", "type": "timestamp", "nullable": true },
    { "source_name": "valid_from", "name": "valid_from", "type": "timestamp", "nullable": false },
    { "source_name": "valid_to", "name": "valid_to", "type": "timestamp", "nullable": true },
    { "source_name": "valid_from_source", "name": "valid_from_source", "type": "string", "nullable": false }
  ],
  "ordering_key": ["id", "origin", "valid_from"]
}
```

The table takes no `partition_by` and no `ttl`: a run must become visible at once, and an old version must not expire.
Every other column must be mapped in the next step.

### 3. Register the pipeline

`POST /v1/pipelines`. It is created disabled:

```json pipeline
{
  "name": "budget-instances-pull",
  "kind": "pull",
  "target": "budget_instances",
  "trigger": { "kind": "schedule", "cron": "0 */5 * * * *" },
  "source": {
    "connection": "dial-core",
    "path": "v1/admin/spending-limits",
    "records": "budgets",
    "expect": { "formatVersion": 1 },
    "as_of": { "field": "configBuiltAt", "max_age": "3m" },
    "confirm_after": "90s"
  },
  "columns": [
    { "column": "id", "source": "id" },
    { "column": "origin", "source": "origin" },
    { "column": "cost_object", "source": "costObject" },
    { "column": "policy", "source": "policy" },
    { "column": "limit_day", "source": "limits.day" },
    { "column": "limit_month", "source": "limits.month" },
    { "column": "expires_at", "source": "expiresAt" }
  ],
  "write": { "mode": "history", "key": ["id", "origin"], "changed_at": "updatedAt" },
  "guards": { "max_closed_percent": 20, "allow_empty": false }
}
```

### 4. Dry run, then enable

Start the dry run from the Runner. It fetches the document and shows what a run would do: the counts and up to 100 changes
with their values. Nothing is written. For the document

```json document
{
  "formatVersion": 1,
  "configBuiltAt": "2026-12-23T10:00:00Z",
  "budgets": [
    {
      "id": "projA/eng-1", "origin": "assignment", "costObject": "projA", "policy": "project",
      "limits": { "day": 10, "month": 200 }, "expiresAt": null, "updatedAt": "2026-12-01T09:00:00Z"
    },
    {
      "id": "projA/team", "origin": "policy", "costObject": "projA", "policy": "projA/team",
      "limits": { "day": null, "month": 1500.5 }, "expiresAt": "2027-06-30T00:00:00Z", "updatedAt": null
    }
  ]
}
```

the answer has `outcome` `pending`, `counts.added` 2 and two changes with `op` `add`. When they are right, enable it with
`PATCH /v1/pipelines/budget-instances-pull` and `{"enabled": true}`. To change an enabled pipeline, disable it first.

### 5. Read the table

```sql
-- the budgets in effect now
SELECT id, limit_month FROM budget_instances WHERE valid_to IS NULL
```

For a past moment `t`, take the rows with `valid_from <= t` and `valid_to` null or later than `t`. `valid_from_source` is
`source` when the start comes from the record's own edit time, and `observed` when it is the time ADAS confirmed the change.

With `"mode": "latest"` the table keeps one row per key instead: no `valid_*` columns, no `changed_at`, and a sort key equal
to `write.key`. A record that leaves the source keeps its last row.

## Choosing the times

A change is written only after a second fetch shows it too, so that an instance of the source that lags behind cannot write
an old state.

- **`confirm_after`** is the wait between the two fetches. Set it above the longest time two instances of the source may
  disagree after an edit. `90s` suits DIAL Core, whose instances reload their config about once a minute.
- **`as_of.max_age`** refuses a document built too long ago (`snapshot_stale`), which catches an instance that no longer
  reloads. Set it to a few times the source's rebuild interval. If it is shorter than that interval, healthy runs fail.
- **`trigger.cron`** should leave more time between runs than `confirm_after`. An edit appears in the table after at most one
  interval plus `confirm_after`. Of several edits between two runs, only the last is seen.

Leave `as_of` out when the document has no such time. Then ADAS cannot tell an older view from a newer one.

## A held run

A confirmed run is held, and writes nothing, when

- more than `max_closed_percent` of the current rows are missing from the document (`history` mode), or
- the document has no record, the table has rows, and `allow_empty` is false.

`state.last_error` of `GET /v1/pipelines/{name}` then says which guard stopped it, and every further run is held too until
the source is right again or somebody approves. A small table is held easily: with 4 budgets, one deletion is 25%.

To approve, check in the dry run that the records are really gone, then approve the held run in the Runner with a
credential that holds `REGISTRY_ADMIN`. The approval covers the change you saw and nothing else: if the source has changed
since, nothing is written and the outcome is `mismatched`. `pull_runs` records who approved.

## Monitoring

`pull_runs` has one row per `applied`, `unchanged` or `held` run, for a year:

```sql
SELECT started_at, outcome, added, changed, removed, deferred, held_by
FROM pull_runs WHERE pipeline = 'budget-instances-pull' ORDER BY started_at DESC LIMIT 20
```

| Metric | Meaning |
|---|---|
| `pull_staleness_seconds{pipeline}` | Time since the last completed run, or since the last change to the pipeline if that is later. It climbs while the Runner is stopped, the source fails or a run is held. |
| `pull_runs_total{pipeline,outcome}` | Runs by outcome |
| `pull_refusals_total{pipeline,error}` | Refused snapshots by error code |

Alert on the first one. Set the limit to a few intervals of the slowest pipeline:

```yaml
groups:
  - name: adas-pull-pipelines
    rules:
      - alert: PullPipelineStale
        expr: max by (pipeline) (pull_staleness_seconds) > 1800
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "Pull pipeline {{ $labels.pipeline }} has not completed a run for 30 minutes"
          description: "See state.last_error of GET /v1/pipelines/{{ $labels.pipeline }}, then the Runner's log."
```

| `last_error` or refusal | What to do |
|---|---|
| `snapshot_format_unsupported` | The source changed its format. Check the mapping against the new one, then change `expect`. |
| `snapshot_stale` | The source did not rebuild in time. Check the source, or raise `max_age`. |
| `snapshot_invalid` | A record does not fit the table, is there twice, or has a null in its key. The message names its position and member, never its value. |
| `payload_too_large` | The document is over `PULL_MAX_RECORDS` or `PULL_MAX_REQUEST_BYTES`. See below. |
| `pull_in_progress` | Another run of the same pipeline is not finished. The next one is served. |

## Size

One run at the default record limit, 50,000 records in a document of tens of MB that changes every one of them, takes on
the order of a second in ADAS. While it is handled, a document needs roughly five times its size in heap, on top of what
the service uses anyway. The default limits fit a heap of 512 MB. Give it
more when large documents arrive beside heavy query traffic. The JVM takes a quarter
of the container's memory as its heap unless it is told otherwise.

Raise `PULL_MAX_RECORDS` or `PULL_MAX_REQUEST_BYTES` together with the memory limit. Pipelines that share a cron post at
the same time, so give large ones different minutes. Members you do not map still travel
and count towards the size.
