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
| 5 | [Tell cost consumers](#changes-for-cost-consumers) | Yes |

---

## 1. Migrations

ADAS 0.25 adds two nullable columns to `dial_usage_log`, `cost_object_id` and `cost_object_source`: the cost object
DIAL Core reports for the caller that started the call chain, and where it came from (see
[`data-sync`](../openspec/specs/data-sync/spec.md), "Reported cost object is persisted").

- ClickHouse `V22` adds the columns with `ALTER ADD COLUMN`, a metadata-only change. Postgres `V68` adds their catalog
  rows, `V67` corrects the `spending_limits_mode` description, and `V69` marks `budget_cost_object` sensitive.
- **`CLICKHOUSE_MIGRATIONS_ENABLED=false`:** apply `V22` by hand **before** the deploy. Startup validation refuses a
  mapping whose columns the table lacks.
- **`POSTGRES_MIGRATIONS_ENABLED=false`:** apply `V67`, `V68` and `V69` by hand. Apply `V68` only **after** ClickHouse
  `V22` exists; too early, `SELECT *` on `dial_usage_log` fails with `UNKNOWN_IDENTIFIER`. `V67` and `V69` can go
  before the deploy.

## 2. Custom mapping file

With `SYNC_MAPPING_FILE` set to your own copy, copy the `cost_object_id` and `cost_object_source` entries from
`mapping/dial-usage-log.yaml`. Without them both columns stay NULL.

## 3. Deploy

Deploy ADAS 0.25. No new property is needed.

## 4. Fill earlier days

Rows ingested before the upgrade read NULL in both columns, and so do rows from a DIAL Core older than 0.51, which
does not report `cost_object`. To fill earlier days, re-ingest them with a backfill that sets `"includeIngested": true`
(see [`data-sync-backfill`](../openspec/specs/data-sync-backfill/spec.md)). Only days whose blobs DIAL Core 0.51 or
newer wrote gain values. The backfill re-writes every row of those days, so row-grain enrichments and aggregate
refreshes run on them again: keep the range small.

---

## Changes for cost consumers

| Change | What they must do |
|---|---|
| `cost_object_id` is set on every row, for API key and token callers alike and whatever the spending-limits mode. `budget_cost_object` is set only on a model call whose limits Core checked. | Attribute spend by `cost_object_id`; keep `budget_cost_object` for budget checks and as a fallback on older rows. |
| `cost_object_id` and `budget_cost_object` are sensitive: a caller's `X-DIAL-COST-OBJECT` header can put a person's name there. A reader without `TABLE_SENSITIVE` on `dial_usage_log` no longer sees `budget_cost_object`, and does not see `cost_object_id`; `cost_object_source` stays visible (see [`table-management`](../openspec/specs/table-management/spec.md), "Seeded column sensitivity on the built-in source tables"). | Grant `TABLE_SENSITIVE` on `dial_usage_log` to readers that attribute spend by cost object. A saved query or dashboard widget that names either column fails for a caller without it; a pipeline refresh is unaffected. |
| `cost_object_source` is `claim`, `key`, `header` or `default`. `default` is Core's default cost object: the caller has no project of its own. | Treat `default` as "no project" rather than as a project. |
| The `spending_limits_mode` description no longer says an API key caller always reads NULL: Core checks an API key caller's model calls too while the mode is `shadow` or `enforce`. With the mode `off`, an API key caller still reads NULL in all five spending-limit columns, and `off` appears on token callers' rows only. | Do not read a NULL `spending_limits_mode` as "an API key call". |

Exact rules: [`data-sync`](../openspec/specs/data-sync/spec.md),
[`table-management`](../openspec/specs/table-management/spec.md).
