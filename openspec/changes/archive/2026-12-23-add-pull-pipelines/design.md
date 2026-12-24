# Design

## Context

See `proposal.md` for the motivation. What shapes the approach:

- The Runner already reads the registry, runs each pipeline on its cron and calls ADAS under one contract version. ADAS
  already owns row validation, the writer credential and the catalog. The new kind keeps that split.
- A source may have several instances that disagree for up to a minute after an edit, so one fetch can show an old state.
- ClickHouse has no transaction across statements. One insert of one block into an unpartitioned table is atomic.
- The row-write checks quote the rejected value in their message. Snapshot values must not reach errors or logs.

## Goals / Non-Goals

**Goals:**

- Fix the Runner-to-ADAS contract, so that both halves can be built in parallel.
- Keep the Runner free of comparison state: after a crash at any step the next run repairs the table.

**Non-Goals:**

- A second scheduler in ADAS. The Runner fires the cron.
- Tracking edits made between two runs. Only the last one is seen.

## The wire contract

The specs are normative. This section shows the whole exchange in one place.

**Feed.** The Runner reads `GET /v1/pipelines?kind=pull&view=compiled`, separately from its `kind=enrich` read:

```json
{ "name": "budget-instances-pull", "kind": "pull", "enabled": true, "generation": 4,
  "target": "budget_instances",
  "trigger": { "kind": "schedule", "cron": "0 */5 * * * *" },
  "source": { "connection": "dial-core", "path": "v1/admin/spending-limits", "records": "budgets",
              "expect": { "formatVersion": 1 },
              "as_of": { "field": "configBuiltAt", "max_age": "3m" }, "confirm_after": "90s" },
  "columns": [ { "column": "id", "source": "id" }, { "column": "origin", "source": "origin" },
               { "column": "limit_month", "source": "limits.month" } ],
  "write": { "mode": "history", "key": ["id", "origin"], "changed_at": "updatedAt" },
  "guards": { "max_closed_percent": 20, "allow_empty": false } }
```

The Runner uses `trigger`, `source.connection`, `source.path`, `generation`, `created_at` and `enabled`. The rest is ADAS's.

**Request.** `POST /v1/pipelines/{name}/snapshot`, header `Adas-Contract-Version: 8`:

```json
{ "generation": 4,
  "confirm_digest": "sha256:…",
  "approve_held": false,
  "document": { "formatVersion": 1, "configBuiltAt": "2026-12-23T10:00:00Z", "budgets": [ … ] } }
```

| Member | Required | Meaning |
|---|---|---|
| `generation` | yes | The declaration the Runner fetched under. |
| `document` | yes | The source's response body, unchanged. |
| `confirm_digest` | no | The digest of the earlier answer this fetch confirms. |
| `approve_held` | no | Release a held change. Needs `confirm_digest` and `REGISTRY_ADMIN`. |

**Response.** `200` for every decision about the change:

```json
{ "outcome": "pending", "digest": "sha256:…", "confirm_after_seconds": 90,
  "as_of": "2026-12-23T10:00:00Z",
  "counts": { "records": 120, "open": 119, "added": 1, "changed": 2, "removed": 0, "deferred": 0 },
  "rows_written": 0 }
```

| `outcome` | Written | What the Runner does next |
|---|---|---|
| `unchanged` | the run record | Nothing. |
| `pending` | nothing | Fetch again after `confirm_after_seconds` and post with `confirm_digest`. |
| `applied` | the rows, then the run record | Nothing. |
| `mismatched` | nothing | Drop the digest. The next cron run starts over. |
| `held` | the run record | Report it. The next cron run starts over; an operator may approve the digest. |

**Refusals.** An `ErrorView`, in the order they are checked:

| Status | `error` | The Runner |
|---|---|---|
| 409 | `runner_contract_required`, `runner_contract_mismatch` | Stops all work, as today. |
| 413 | `payload_too_large` | Reports it. |
| 404 | `unknown_pipeline` | Waits for its next feed read. |
| 403 | `pipeline_access_denied`, `forbidden` | Reports it. |
| 422 | `pipeline_validation_failed` | Reports it. |
| 409 | `pipeline_conflict` (disabled) | Waits for its next feed read. |
| 409 | `pull_declaration_changed` | Reads the feed again. |
| 409 | `pull_in_progress` | Waits for the next cron run. |
| 422 | `snapshot_format_unsupported`, `snapshot_stale`, `snapshot_invalid` | Reports it. |
| 503 | `clickhouse_unavailable` | May post the same body again. |

Posting the same body again is always safe. If the first attempt was applied, the answer is `unchanged`.

**What the Runner must keep to:**

- Post only a complete `2xx` JSON object. A truncated or non-JSON response is a failed fetch and never reaches ADAS.
- Pass `document` through without rounding numbers, and never log it.
- Keep the pending digest with the scheduled second fetch, holding no worker thread. While it waits, skip cron fires.
- Allow at least 60 seconds for the answer.

**Dry run.** `POST /v1/pipelines/{name}/snapshot/preview` takes `generation` and `document`, under the credential of the
person who asked, as `trial-input` does. It answers `outcome` (`unchanged`, `pending` or `held`), the digest, the counts
and up to 100 `changes`.

## Decisions

**1. The source's body travels inside a JSON envelope.** Sending it raw, with the digest in headers, would avoid one
level of nesting but put the contract in two places and leave no room to grow. ADAS maps the document rather than the
Runner, so the Runner holds no per-pipeline logic and there is one validator.

**2. Decisions are `200` with an `outcome`; refusals are errors.** A pending or held change is an expected answer that the
Runner acts on, and it carries counts, which an `ErrorView` cannot.

**3. The request names the `generation`.** The Runner polls the feed, so it can fetch from a path that the declaration
no longer names. Without the check ADAS would map one source's body with another's columns.

**4. The dry run is its own endpoint.** It needs `REGISTRY_ADMIN` and returns values, while the snapshot endpoint needs
only the target's write grant and returns counts. One endpoint with a flag would need two gates and two response shapes.

**5. The digest is stateless.** It covers the declaration's generation and the sorted changes: the operation, the key,
the new values and the source's edit time. It leaves out the times ADAS assigns, so two fetches of one change agree.
Storing the pending change instead would need cleanup and a second source of truth.

**6. One rule decides whether a snapshot may override a version.** A change is accepted when the record's edit time is
later than the stored version's start (or end, for a closed one). Otherwise it is accepted only when `as_of` is later
than the moment ADAS wrote that version. Such a snapshot was built after the version was known, so it cannot be a stale
view of it. If neither holds, the change is `deferred` to a later run.

This covers a lagging instance that shows an old value, still lists a deleted record or misses a new one. It also covers
a restore in the source that brings back old edit times: ignoring older records outright would keep the wrong version
until someone edits the record again. With this rule the restored version is taken at the first run whose snapshot was
built after ADAS wrote the open one, and is dated by when ADAS saw it. Without `as_of`, only the confirmation protects.

**7. The wait is declared, as `source.confirm_after`.** Like `max_age`, it depends on how fast the source's instances
agree. Keeping both on the declaration lets one edit change both. The Runner gets the value in the `pending` answer.

**8. Comparison and writing run on the primary.** The comparison must see the last run's rows, so it reads with `FINAL`
on the replica that writes, after syncing the target there. Reads use the read-only credential, and inserts the writer.

**9. All rows go in one insert of one block.** The target may not be partitioned, and the insert sets its block limits
above the largest run and turns parallel parsing off. A change writes two rows, so a run may write twice
`pull.max-records`. If an insert is cut short anyway, the next comparison repairs it: a key with two open versions has
the older one closed.

**10. A per-pipeline PostgreSQL advisory lock, tried once.** A second call answers `409` at once. Waiting would hold a
Runner thread and then compare a snapshot that has grown old.

**11. An enabled `pull` pipeline cannot be re-declared.** This is the `aggregate` rule: a new key or mode over a filled
table needs a decision, not an in-flight switch. The gate runs again on every snapshot, because the target may change.

**12. Snapshot errors carry no value.** The shared row checks gain a mode that names the record's position, the column
and the rule only.

**13. `pull_runs.digest` and `approved_by` are `sensitive`.** A digest over one small change can be guessed by trying
values, and `approved_by` is an identity. Both stay available to a caller with the clearance.

**14. Staleness comes from PostgreSQL.** A new `last_completed_at` column on `pipeline` records the last run that was
applied or unchanged. Every instance reads it once a minute, so the gauge is right after a restart and equal on all
instances. A gauge held in memory would vanish on restart, just when a stopped Runner should raise it. `last_run_at`
cannot serve: it also moves on a failure.

**15. The path has no leading slash.** The setting and the declaration reuse the application-route grammar, which is
relative to the connection's base URL.

**New configuration:** `pull.max-records` (`PULL_MAX_RECORDS`, 50000) and `pull.max-request-bytes`
(`PULL_MAX_REQUEST_BYTES`, 64MB).

**Migrations:** ClickHouse V25 creates `pull_runs`. PostgreSQL V72 widens the kind, input, completeness and setting-name
checks, adds the check that a `pull` pipeline is scheduled, adds `last_completed_at` (not audited) and registers `pull_runs`.

## Risks / Trade-offs

- [One bad record stops the whole pipeline. DIAL Core accepts an amount of any size, while a `decimal` column holds 26
  digits before the point] → The error names the record and the column, and the staleness gauge climbs. Skipping the
  record would close its version and look like a deletion.
- [With a few records, removing one exceeds 20%, so small tables are held often] → The percentage is per pipeline, and a
  held digest can be approved. See Open Questions.
- [A large snapshot is held in memory: its text and its parsed form] → The byte limit is checked before parsing and the
  lock allows one run per pipeline. A load test at the record limit is part of the tasks.
- [Clock skew between the source and ClickHouse weakens decision 6] → A deferred or early change is corrected by a later
  run. The confirmation still applies.
- [Adding a mapped column makes every record differ once] → Each gets one new version, dated by when ADAS saw it.
- [An installation already has a user table named `pull_runs`] → `V25` creates the table only if it is absent, as every
  ClickHouse migration does, so it keeps the user's table; `V72` then stops startup when the catalog lists it. The upgrade
  notes say to rename or drop the table before the deploy, and how to create `pull_runs` when that was missed.
- [The contract version is raised here while the Runner's half is built separately] → The bump is the last task group, so
  the rest can be reviewed without stopping enrichment pipelines.

## Migration Plan

1. Release ADAS and the Runner together: stop the Runner, deploy ADAS, deploy the Runner.
2. Nothing runs by itself: there is no `pull` pipeline, and `pull-sources` is empty.
3. Per source: configure the connection in the Runner, allow the pair in `pull-sources`, create the table and the
   pipeline, do a dry run, then enable it.

Rollback: disable and delete the `pull` pipelines first, because an older build cannot read the kind, then deploy both
older services. The widened checks and `pull_runs` can stay.

## Open Questions

- Should the removal guard also need a minimum number of removed records, so that small tables are not held for one
  deletion? It would be one more optional `guards` member, and nothing else in this design would change.
