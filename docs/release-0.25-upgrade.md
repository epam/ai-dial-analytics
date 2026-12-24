# ADAS 0.25 — upgrade guide

From **ADAS 0.24** to **0.25**. On an older build, first follow [`release-0.24-upgrade.md`](release-0.24-upgrade.md).

**Where changes go.** Make every change in the deployment's Helm values, not inside a running pod. A change made with
`kubectl edit` is lost on the next redeploy.

---

## Checklist

| # | Step | Required |
|---|---|---|
| 1 | [Migrations](#1-migrations) | Only with migrations off |
| 2 | [Custom mapping file](#2-custom-mapping-file) | Only with `SYNC_MAPPING_FILE` |
| 3 | [Deploy](#3-deploy) | Yes |
| 4 | [Fill earlier days](#4-fill-earlier-days) | Optional |
| 5 | [Import the usage tables from the recommended catalog](#5-import-the-usage-tables-from-the-recommended-catalog) | If DIAL Chat's usage pages read this ADAS |
| 6 | [Correct the session token totals](#6-correct-the-session-token-totals) | If you use `sessions` from the recommended catalog |
| 7 | [Tell cost consumers](#changes-for-cost-consumers) | Yes |
| 8 | [Tell analytics consumers about the API key, router pick and cache TTL columns, nested object reads and session token totals](#changes-for-analytics-consumers) | Yes |
| 9 | [Alert on values replaced with a fallback](#changes-for-operators) | Recommended |

---

## 1. Migrations

ADAS 0.25 adds two nullable columns to `dial_usage_log`, `cost_object_id` and `cost_object_source`: the cost object
DIAL Core reports for the caller that started the call chain, and where it came from (see
[`data-sync`](../openspec/specs/data-sync/spec.md), "Reported cost object is persisted").

It also adds five columns for fields a newer DIAL Core reports: `api_key_id` and `api_key_uid`, the API key that
started the call chain and its uid;
`selection_router` and `selection_attempt`, the router pick that served a request; and `cache_creation_tokens_by_ttl`,
the cache writes split by TTL, a `JSON` column (see [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported API
key is persisted", "Reported router pick is persisted" and "Reported cache writes per TTL are persisted").

One more nullable column, `budget_package`, holds the package through which the budget that decided covers the call (see
[`data-sync`](../openspec/specs/data-sync/spec.md), "Reported budget package is persisted").

- ClickHouse `V22`, `V23` and `V24` add the columns with `ALTER ADD COLUMN`, a metadata-only change. Postgres `V68`,
  `V70` and `V71` add their catalog rows, `V67` corrects the `spending_limits_mode` description, `V71` also corrects the
  `budget_outcome` one, and `V69` marks `budget_cost_object` sensitive.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false`:** apply `V22`, `V23` and `V24` by hand **before** the deploy. Startup
  validation refuses a mapping whose columns the table lacks.
- **`POSTGRES_MIGRATIONS_ENABLED=false`:** apply `V67` to `V71` by hand. Apply `V68`, `V70` and `V71` only **after**
  ClickHouse `V22`, `V23` and `V24` are applied; too early, `SELECT *` on `dial_usage_log` fails with
  `UNKNOWN_IDENTIFIER`. `V67` and `V69` can go before the deploy.

## 2. Custom mapping file

With `SYNC_MAPPING_FILE` set to your own copy, copy the `cost_object_id`, `cost_object_source`, `api_key_id`,
`api_key_uid`, `selection_router`, `selection_attempt`, `cache_creation_tokens_by_ttl` and `budget_package` entries from
`mapping/dial-usage-log.yaml`. Without them those columns stay NULL, and `cache_creation_tokens_by_ttl` stays `{}`.

## 3. Deploy

Deploy ADAS 0.25. No new property is needed.

**`SYNC_SENSITIVE_COLUMNS` set to a list or `none`:** ingest leaves out every column the catalog flags sensitive that
no entry names. In 0.25 that includes `budget_cost_object`, `cost_object_id`, `api_key_id` and `api_key_uid` on
`dial_usage_log`, which then read NULL on new rows. To keep writing them, add entries such as
`dial_usage_log.api_key_id` in the same deploy, not before it: 0.24 refuses to start with an entry that names no column
(see [`data-sync`](../openspec/specs/data-sync/spec.md), "Sensitive columns can be excluded from ingest").

**An enrich pipeline whose JSONata input reads an `object` column:** the input now receives the nested document (see
[Changes for analytics consumers](#changes-for-analytics-consumers)). An expression that reads a nested member by its
dotted key, such as `"ctx.tags"`, evaluates to nothing once 0.25 runs. Before the deploy, find such pipelines in
`GET /v1/pipelines?kind=enrich` and disable them. After it, read the member by its path (`ctx.tags`), check the input
with a preview, and enable them again.

## 4. Fill earlier days

Rows ingested before the upgrade read NULL in the two cost object columns, and so do rows from a DIAL Core older
than 0.51, which does not report `cost_object`. To fill earlier days, re-ingest them with a backfill that sets `"includeIngested": true`
(see [`data-sync-backfill`](../openspec/specs/data-sync-backfill/spec.md)). Only days whose blobs DIAL Core 0.51 or
newer wrote gain values. The backfill re-writes every row of those days, so row-grain enrichments and aggregate
refreshes run on them again: keep the range small.

`budget_package` fills the same way, but only from days whose blobs carry `spending_limits.package`. DIAL Core 0.51 does
not write it.

## 5. Import the usage tables from the recommended catalog

The [recommended catalog](recommended-catalog/README.md) adds two per-user rollups that DIAL Chat's usage pages read,
each with its pipeline:

- `user_usage_hourly` (`user_usage_rollup`): one row per user, UTC hour, root deployment, deployment, client, root
  client and budget, with requests, calls, spend and tokens. The budget is identified by `budget_cost_object`,
  `budget_policy` and `budget_assignment`; the assignment stays the same when it is pointed at another policy.
- `user_sessions_daily` (`user_sessions_rollup`): one row per user, UTC day, session, budget and root client, with the
  first and last request, spend, model calls, tokens, turns and MCP tool calls. Calls outside any session have an empty
  `client_session_id`.

Both count tokens on priced calls only, so an application's own report is not added on top of its models, and both
carry `root_client_type`, the client that started the chain. Every measure sums over rows except three in
`user_sessions_daily`: take the earliest `first_request_at` and the latest `last_request_at`, and count turns over
several rows with `array_length(groupUniqArrayArray(trace_ids))`.

1. **Import.** In the Admin UI, open **Import Config** and choose
   [`recommended-catalog/adas-catalog.json`](recommended-catalog/adas-catalog.json). Under **Skip if exists** the two
   tables and pipelines are created and the rest is kept as it is. The bundle is now `format_version` 4, which ADAS 0.24
   and later read.
2. **Grant access.** The new tables have no grants. Grant the role that reads them with
   `PUT /v1/tables/{name}/access?role={role}`, with `sensitive` if it reads budgets: the three budget columns are
   sensitive.
3. **Keep the budget columns in ingest.** With `SYNC_SENSITIVE_COLUMNS` set to a list or `none`, add
   `dial_usage_log.budget_cost_object`, `dial_usage_log.budget_policy` and `dial_usage_log.budget_assignment`.
   Otherwise they read NULL on new rows, and both rollups file those calls under an empty budget.
4. **Enable** `user_usage_rollup` and `user_sessions_rollup`, after `usage-client-identity-live`. They start with no
   cursor and recompute every key from the start of `dial_usage_log`, so past hours and days the usage log still holds
   are included without a backfill. The tables fill in as the pipelines catch up.

An installation that already created a table or pipeline under one of these names by hand keeps it as it is under
**Skip if exists**: its entry is `SKIP`, with `differs: true` where it differs from the bundle. A preview under
**Overwrite** shows what an update would change. A table whose sort key differs from the bundle's is `FAIL` there,
because a sort key cannot change in place: delete that table and its pipeline, then import again.

Details: [`catalog-promotion.md`](catalog-promotion.md),
[`aggregate-pipeline`](../openspec/specs/aggregate-pipeline/spec.md).

## 6. Correct the session token totals

`sessions_rollup` now sums `prompt_tokens`, `completion_tokens`, `total_tokens`, `cached_prompt_tokens` and
`cache_creation_tokens` over priced calls only. Before, a router or application that reports the tokens of the models it
called was counted on top of them. `reasoning_tokens` still sums every hop. The change needs no migration, but existing
`sessions` rows keep the old totals until the pipeline rebuilds them. Do this after the deploy: 0.25 bounds the memory a
rebuild from zero needs.

1. **Check for models with no price.** Their calls no longer count towards these columns. Give each one a price in DIAL
   Core first if its tokens matter; a price added later does not change calls already logged.
2. **Check that the usage log still covers your sessions.** The rebuild recomputes a session from the rows
   `dial_usage_log` still holds. A session whose rows have all expired keeps its old totals, and one whose rows have
   partly expired is recomputed from the rest alone, in every column.
3. **Import** the [recommended catalog](recommended-catalog/README.md) under **Overwrite**, after reading the preview: it
   updates every object that differs, and a measure you added to `sessions_rollup` is replaced with the bundle's list. If
   you customised the pipeline, disable it and add `"where": "deployment_price IS NOT NULL"` to the five measures instead.
4. **Enable** `sessions_rollup`. It recomputes every session from the start of `dial_usage_log`, up to
   `AGGREGATE_WINDOW_LIMIT` rows a minute by default. Until it catches up, `sessions` does not show new activity.

---

## Changes for cost consumers

| Change | What they must do |
|---|---|
| `cost_object_id` is set on every row, for API key and token callers alike and whatever the spending-limits mode. `budget_cost_object` is set only on a model call whose limits Core checked. | Attribute spend by `cost_object_id`; keep `budget_cost_object` for budget checks and as a fallback on older rows. |
| `cost_object_id` and `budget_cost_object` are sensitive: a caller's `X-DIAL-COST-OBJECT` header can put a person's name there. A reader without `TABLE_SENSITIVE` on `dial_usage_log` no longer sees `budget_cost_object`, and does not see `cost_object_id`; `cost_object_source` stays visible (see [`table-management`](../openspec/specs/table-management/spec.md), "Seeded column sensitivity on the built-in source tables"). | Grant `TABLE_SENSITIVE` on `dial_usage_log` to readers that attribute spend by cost object. A saved query or dashboard widget that names either column fails for a caller without it; a pipeline refresh is unaffected. |
| `cost_object_source` is `claim`, `key`, `header` or `default`. `default` is Core's default cost object: the caller has no project of its own. | Treat `default` as "no project" rather than as a project. |
| The `spending_limits_mode` description no longer says an API key caller always reads NULL: Core checks an API key caller's model calls too while the mode is `shadow` or `enforce`. With the mode `off`, an API key caller still reads NULL in all six spending-limit columns, and `off` appears on token callers' rows only. | Do not read a NULL `spending_limits_mode` as "an API key call". |
| `budget_package` names the package through which the budget that paid, or the budget or cap behind an `exhausted` outcome, covers the call. It is NULL when that budget covers every deployment, lists the deployment by name or has no package holding it, on rows ingested before the upgrade until they are re-ingested, and with a DIAL Core that does not report the field. When several packages of the budget hold the deployment, it names the first by name. | To split budget spend by package, sum `deployment_price` by `budget_package` over rows with `budget_outcome` `paid`, and keep the NULL group: it holds the rest of the spend. |
| `budget_package` is visible to every reader of `dial_usage_log`, unlike `budget_policy` and `budget_assignment`. | Do not name a DIAL Core package after a person. |
| The `budget_outcome` description now says that `exhausted` also means a used-up spending cap, not only a used-up budget, and that `no_budget` also covers a named or default budget that does not apply and a call that names none where DIAL Core requires it. A used-up cap that is not attached to a budget is reported in `enforce` mode only. | Do not read `exhausted` as "every budget was used up", or `no_budget` as "the caller has no budget". Do not estimate the refusals by such caps from `shadow` mode rows. |

---

## Changes for analytics consumers

The five columns fill once DIAL Core reports the fields. With a DIAL Core that does not, they read NULL, and
`cache_creation_tokens_by_ttl` reads `{}`. Rows ingested before the upgrade read the same; re-ingesting them gains
nothing, because their blobs do not carry the fields.

| Change | What they must do |
|---|---|
| `api_key_id` names the API key that started the call chain, on every row of it whatever the spending-limits mode. It is NULL for a token caller and for a config-file key that declares no id. It is sensitive: an administrator names the key, and the name can name a person. | Attribute spend to an API key by `api_key_id`, summing `deployment_price`. Grant `TABLE_SENSITIVE` on `dial_usage_log` to readers that need it. |
| `api_key_uid` is set only for a key managed through DIAL Core's API. An update keeps it; a key deleted and created again under the same name keeps its `api_key_id` but gets a new uid. It is sensitive like `api_key_id`, because Core derives it from the key's name and creation time. | Group by `api_key_uid` to tell such keys apart. Expect NULL for a config-file key until it is migrated to Core's storage. |
| `selection_router` and `selection_attempt` are set only on the row of the deployment that served a request a router decided. `1` is the router's first pick; a higher number means a fallback served it. | Measure a router's first-pick rate as the share of its rows with `selection_attempt = 1`. |
| `cache_creation_tokens_by_ttl` holds the cache writes split by TTL, such as `{"1h": 300, "5m": 200}`. Its counts sum to at most `cache_creation_tokens`; the rest was priced without a TTL. A TTL the upstream adds later appears without an ADAS change. | Read one TTL with `json_extract_long(cache_creation_tokens_by_ttl, '1h')`, which gives `0` for a TTL with no writes. |
| An `object` column (`jwt_claims`, `request_tags`, an enrich pipeline's object output) reads back as the nested document it stores, its members in key order, on every query surface, CSV download and Flight SQL alike, and so does each document `group_uniq_array` collects from one. Before, a nested member came back as one dotted key, so a stored `{"ctx": {"tags": ["a"]}}` read as `{"ctx.tags": ["a"]}`. A key that is a URL, such as a namespaced claim `https://example.com/roles`, is the exception: it stays one key, and so does a member stored under it (`"https://example.com/app_metadata.plan"`). An enrich pipeline input bound to an `object` column now receives the nested document too (for a JSONata input, see [Deploy](#3-deploy)). `map` columns such as `log_attributes` are unchanged: their keys are data, so `http.method` stays one key (see [`structured-query`](../openspec/specs/structured-query/spec.md), "Response envelope"). | Read a nested member by its path (`row.claims.ctx.tags`), not by a dotted key (`row.claims["ctx.tags"]`). Filters and `json_extract_*` paths are unchanged. |
| New `PUT /v1/tables/{name}/schema` saves the draft schema of a table that is not materialized yet. A draft may be incomplete, creates nothing in ClickHouse, and is returned by `GET /v1/tables/{name}` (see [`table-management`](../openspec/specs/table-management/spec.md), "Save a draft table schema"). | Save work in progress with `PUT`. Publish as before, by sending the complete schema to `POST` on the same path. |
| `POST /v1/tables/{name}/schema` clears a stored `identity_column` or `version_column` the body omits. Before, a retry on a `FAILED` table kept it. It also answers 409 for an enrichment whose source table is not `ACTIVE`. | Send the whole schema on a retry. Publish a source before its enrichments. |
| Token columns of `sessions`, except `reasoning_tokens`, count priced calls only once `sessions_rollup` is updated and rebuilt (see [Correct the session token totals](#6-correct-the-session-token-totals)). Totals drop where a router or application repeated its models' tokens, and ratios such as the cache hit rate shift. A session with no priced call reads NULL, where it could read `0` or a number before. | Treat NULL as "no priced call". Do not compare totals saved before the rebuild with those after it. |
| `PATCH /v1/tables/{name}/schema` accepts `version_column` on a source that has none, once, and an `OVERWRITE` import applies the same (see [`table-management`](../openspec/specs/table-management/spec.md)). Import entries can carry two new values: `update_schema` in `changes[].op` and `scan_start` in `effects[].kind`. Before, such a table could only be deleted and created again. | Accept the new values in a client that lists the known ones. Before importing, read `scan_start` in the preview: that enabled pipeline starts reading the table from the beginning, and an `llm` one calls its model for every row. |

---

## Changes for operators

| Change | What they must do |
|---|---|
| A producer value that cannot be read as its column's kind (text in a numeric column, for example) is stored as the column's fallback and is **not** recorded in the failure ledger. `sync.values.coercion.failures{table,column,kind}` is the only signal (see [`data-sync`](../openspec/specs/data-sync/spec.md), "A value that fails to coerce to its column's kind is counted and falls back like an absent one"). | Alert on `sum by (table, column, kind) (increase(sync_values_coercion_failures_total[15m])) > 0`. After a mapping fix, re-ingest the affected days with a backfill that sets `"includeIngested": true`; a producer fix helps only later blobs ([`column-mapping`](column-mapping.md)). |
| An `object` column (`cache_creation_tokens_by_ttl`, `jwt_claims`, `request_tags`) now reads only a JSON object. A scalar or an array is a coercion failure stored as `{}`, where before it reached ClickHouse, which refused it and parked the whole blob as `rejected_by_server`. | Nothing beyond the coercion alert above, which now counts these under `kind=object`. A blob parked for this reason before the upgrade can be requeued. |
| New `SYNC_INGEST_THREADS` (default `1`, between `1` and `32`): a poll cycle reads, decompresses and parses up to that many blobs at a time, and the request-delta stage hashes and rewrites bodies on the same threads. The rows written are the same for any value. The timer `poll.read.wait` shows how long a cycle waited for blobs not read yet. New `SYNC_INGEST_READ_AHEAD_BYTES` (default `64MB`) bounds what each reading thread holds ahead of the write (see [`data-sync`](../openspec/specs/data-sync/spec.md), "Ingest spreads its CPU work over threads without changing what it writes"). | Nothing at `1`. To ingest faster or catch up a backlog, raise the threads and give the pod about one more core per thread. Add up to threads × the read-ahead budget (64 MiB at the default) to the memory limit. With blobs larger than the budget the threads barely overlap: raise it near a blob's decompressed size. |
| A refresh of an aggregate pipeline bucketed on `request_time` reads an enrichment aligned on it (such as `usage_client_identity`) only for the buckets its window dirtied. Before, every refresh keyed that join on the whole input, or joined the whole enrichment when no source-only filter keyed it, whatever the window (see [`aggregate-pipeline`](../openspec/specs/aggregate-pipeline/spec.md), "A bucketed recompute bounds an aligned enrichment by the dirty buckets' span"). | Nothing. The rollup writes the same rows. A schedule slowed down to limit refresh cost can go back to its intended cadence. |
| An enrich pipeline's scan and preview, a Class-1 materialize and an aggregate refresh key each enrichment join on the source-only conjuncts of a `filter` that also reads an enrichment column, such as the `request_time` bound in `request_time >= '…' AND "usage_client_identity.client_type" != 'chat'`. Before, such a filter keyed nothing, so a row-grain pipeline's first scan (no `cursor`) and a preview with no `from` read every joined enrichment over the source's whole history and could exceed the pipeline memory budget. A Class-1 (`sql`) preview keyed nothing under any filter or `from`; it now keys like its materialize whenever either bounds the read (see [`enrichment-runtime`](../openspec/specs/enrichment-runtime/spec.md), "Scan projection and version isolation"). | Nothing. The same rows are read. A first scan or preview refused with `pipeline_read_budget_exceeded` or `pipeline_preview_budget_exceeded` under such a filter can be retried. |
| A row-grain enrich pipeline's scan, preview and trial-input read select their page's rows first, then read each enrichment the pipeline reaches only through a bound input, such as `dial_usage_log_payload.request_body`, for those rows alone. Before, that join read every body between the read's lower bound and the horizon, however few rows the page returned, so a first scan, a scan whose cursor lagged, or a preview with no `from` could exceed the pipeline memory budget even under a narrow `filter` time bound (see [`enrichment-runtime`](../openspec/specs/enrichment-runtime/spec.md), "A row-grain scan page reads its deferred enrichments for the page's keys only"). | Nothing. The pages hold the same rows. A scan or preview refused with `pipeline_read_budget_exceeded` or `pipeline_preview_budget_exceeded` over a heavy bound input can be retried. |
| An aggregate refresh whose `filter` (or SQL `WHERE`) reads an enrichment column probes at most `AGGREGATE_WINDOW_LIMIT` input rows past its cursor, taken from the source alone, before it joins the enrichment. Before, such a probe joined the enrichment for every input row past the cursor. From cursor zero (a new or re-declared pipeline) or behind a long backlog, that could exceed the pipeline memory budget on every tick. A run of input rows none of which matches the filter now writes nothing and moves the cursor past them, never past a referenced enrichment's materialized position. An enrichment that imposes no clamp, such as one whose writing pipeline reads a different table, caps nothing: rows whose value it has not written yet are passed over, where before a probe that matched nothing waited for them; `has_more` says whether the probed rows filled the limit (see [`aggregate-pipeline`](../openspec/specs/aggregate-pipeline/spec.md), "A window probe that joins an enrichment is bounded by its candidate span"). | Nothing. A refresh that failed with `pipeline_read_budget_exceeded` on its probe succeeds on its next tick. A refresh can now report `rows_written: 0` with `has_more: true` while it moves past non-matching rows. |

Exact rules: [`data-sync`](../openspec/specs/data-sync/spec.md), [`aggregate-pipeline`](../openspec/specs/aggregate-pipeline/spec.md),
[`enrichment-runtime`](../openspec/specs/enrichment-runtime/spec.md), [`class1-enrichment`](../openspec/specs/class1-enrichment/spec.md),
[`table-management`](../openspec/specs/table-management/spec.md), [`structured-query`](../openspec/specs/structured-query/spec.md).
