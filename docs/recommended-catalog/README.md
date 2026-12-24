# Recommended catalog

[`adas-catalog.json`](adas-catalog.json), next to this file, is a catalog bundle with the **recommended
configuration** for a new ADAS installation: the user tables and pipelines that the analytics UI, the evaluation
framework and DIAL Chat's usage pages expect. Import it once instead of creating each object by hand. Behaviour of
the import itself is specified in [`openspec/specs/catalog-export-import/spec.md`](../../openspec/specs/catalog-export-import/spec.md).

The bundle holds **definitions only**: table schemas, column metadata and pipeline definitions. It holds no rows, no
grants and no Enrichment Runner state. The pipelines fill the tables from `dial_usage_log` once they are armed.

## What it contains

| Object                       | Kind                          | What it does                                                                                                        |
|------------------------------|-------------------------------|---------------------------------------------------------------------------------------------------------------------|
| `usage_client_identity`      | enrichment table              | Per event: client (Chat, DIAL CLI, Claude Code, Claude Desktop, Codex, OpenCode), normalised session id, auth kind. |
| `usage-client-identity-live` | `enrich` pipeline (SQL)       | Fills `usage_client_identity` from request headers and JWT claims.                                                  |
| `sessions`                   | source table, `upsert_by_key` | One row per client session: turns, tokens of priced calls, cost, durations, principal.                              |
| `sessions_rollup`            | `aggregate` pipeline          | Rolls `dial_usage_log` up into `sessions` every 15 minutes.                                                         |
| `usage_request_baggage`      | enrichment table, 1-year TTL  | Per event that sent one: the W3C `baggage` request header.                                                          |
| `usage-request-baggage-live` | `enrich` pipeline (SQL)       | Fills `usage_request_baggage` from the captured request tags.                                                       |
| `user_usage_hourly`          | source table, 1-year TTL      | Per user, UTC hour, root deployment, deployment, client, root client and budget: requests, calls, spend, tokens.    |
| `user_usage_rollup`          | `aggregate` pipeline (SQL)    | Rolls `dial_usage_log` up into `user_usage_hourly` every 5 minutes.                                                 |
| `user_sessions_daily`        | source table, 1-year TTL      | Per user, UTC day, session, budget and root client: first and last request, spend, model calls, tokens, turns.      |
| `user_sessions_rollup`       | `aggregate` pipeline (SQL)    | Rolls `dial_usage_log` up into `user_sessions_daily` every 5 minutes.                                               |

The bundle requires the `dial_usage_log` and `dial_usage_log_payload` system tables (listed under
`required_system_tables`). `usage_request_baggage` keeps the header for a year, the usage log's default retention, where
`dial_usage_log_payload.request_tags` expires sooner. No pipeline calls a model, so the bundle needs no DIAL deployment on
the target.

## Why it is useful

- **Sessions tab.** The analytics UI always ships a Sessions tab, which reads `sessions` and `usage_client_identity`.
  Without these two tables and their pipelines the tab has nothing to show.
- **Evaluation framework.** Parts of the evaluation framework read `usage_request_baggage`: evaluation traffic tags
  its requests with `baggage` keys such as `eval.run.id` and `testcase.id`, and this table is where they are kept and
  filtered.
- **Usage pages.** DIAL Chat shows each user their own usage history, budgets and sessions from `user_usage_hourly` and
  `user_sessions_daily`. Both are sorted by `user_hash` first, so one user's read is a key-range scan rather than a
  pass over `dial_usage_log`.

The table and column descriptions in the bundle document each column in detail; after the import they are served by
`GET /v1/tables/{name}`.

## Importing it

Import `adas-catalog.json` using the UI. Review the import preview before confirming: it must report no validation
errors. Under `SKIP_IF_EXISTS`, objects that already exist are kept unchanged; to bring them to this version of the
bundle, see [Updating an installation](#updating-an-installation). The general sequence is in
[`catalog-promotion.md`](../catalog-promotion.md).

Points specific to this bundle:

- **`dial_usage_log_payload` must be ACTIVE.** Both enrichments read `request_tags` from it.
- **`env_specific` lists the cron triggers.** Adjust them after the import if the defaults do not suit the
  installation.
- **Grant access.** The imported tables have no grants: this bundle carries no access (a bundle exported with
  `include_access: true` brings its own; see [`catalog-promotion.md`](../catalog-promotion.md)). Grant each role with
  `PUT /v1/tables/{name}/access?role={role}`
  (see [`row-level-security.md`](../row-level-security.md)). `usage_client_identity` and `sessions` carry
  personal-data columns marked `sensitive` (user email and display name). `usage_client_identity` is an enrichment:
  grant `dial_usage_log`, and its sensitive columns follow the usage log's read-column policies. `sessions` is a
  rollup target with grants of its own; give a role `"columns": {"selector": "all"}` on it only when it may see
  personal data. `user_usage_hourly` and `user_sessions_daily` are rollup targets too, and mark `budget_cost_object`,
  `budget_policy` and `budget_assignment` `sensitive`: give the role that reads a user's budgets
  `"columns": {"selector": "all"}` on them.
- **`SYNC_SENSITIVE_COLUMNS`.** Where it is set to a list or `none`, it must name `dial_usage_log.budget_cost_object`,
  `dial_usage_log.budget_policy` and `dial_usage_log.budget_assignment`. Otherwise ingest writes them as NULL, and both
  usage rollups file every call under an empty budget.
- **Arm in order.** Enable `usage-client-identity-live` and `usage-request-baggage-live` first, then
  `sessions_rollup`, `user_usage_rollup` and `user_sessions_rollup`, which read `usage_client_identity`.
- **Expect a first rebuild.** The three aggregate pipelines start with no cursor and rescan `dial_usage_log` on their
  first runs (see step 5 of [`catalog-promotion.md`](../catalog-promotion.md)), so their tables cover every day the usage
  log still holds, with no backfill. The Sessions tab and the usage pages fill in as the pipelines catch up.

## Updating an installation

When this bundle changes — a new column, reworded descriptions, a changed expression — an installation that imported
an earlier version takes the change by importing the new bundle with `resolution_policy=OVERWRITE` (step 7 of
[`catalog-promotion.md`](../catalog-promotion.md)):

1. **Preview with `OVERWRITE`.** Each object that changed is `UPDATE`, and its `changes` say what the import does.
   `not_applied` lists what it keeps: columns the installation added, its cron triggers and TTLs, and any column it
   marked `sensitive`. An object it cannot update is `FAIL` with the reason. A `scan_start` effect on `sessions` names a
   pipeline of yours that starts reading it from the beginning, which costs model calls when it is an `llm` one.
2. **Import with `OVERWRITE`.** Running it again changes nothing. A `sessions` table created without a `version_column` is
   given one, and keeps its rows. Import the bundle unedited: once the table has the column, a copy with
   `version_column` removed is refused.
3. **Re-arm each aggregate pipeline** whose entry carries `rearm_required`: an enabled aggregate is re-declared
   disabled. The `enrich` pipelines keep running, and an aggregate rebuilds from zero once armed.
4. **Backfill** an `enrich` pipeline whose entry carries `existing_rows_not_rederived`, over the period its rows should
   be recomputed for. Rows past the payload retention keep their earlier values.
