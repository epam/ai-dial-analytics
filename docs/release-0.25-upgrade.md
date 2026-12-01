# ADAS 0.25 — upgrade notes

What an environment has to do to move from **0.24** to **0.25**. An environment on an earlier build first
follows [`release-0.24-upgrade.md`](release-0.24-upgrade.md).

## Root deployment on `dial_usage_log`

DIAL Core reports, on every analytics record of a request, the deployment or route the client called: an alias,
router, application, route or model. ADAS stores it in the nullable column `root_deployment` of `dial_usage_log`,
tagged `deployment` (see [`data-sync`](../openspec/specs/data-sync/spec.md), "Reported root deployment is
persisted"). Cost under what the user called is `sum(deployment_price)` grouped by it; `sum(total_price)` counts
nested calls more than once.

- **Migrations.** ClickHouse `V19` adds the column with `ALTER ADD COLUMN`, a metadata-only change that needs no new
  grant. Postgres `V60` adds its catalog row. With `CLICKHOUSE_MIGRATIONS_ENABLED=false`, apply `V19` by hand
  **before** starting the new build: startup validation refuses a mapping whose columns the table lacks. With
  `SYNC_VALIDATE_SCHEMA=false` as well, ingest refuses every blob (see the next section) until `V19` is
  applied. With `POSTGRES_MIGRATIONS_ENABLED=false`, apply `V60` by hand too: without it ingest fills the column,
  but no query surface knows it (`unknown field`), and nothing warns at startup.
- **A custom mapping file needs the entry.** With `SYNC_MAPPING_FILE` set to your own copy, copy the
  `root_deployment` entry from `mapping/dial-usage-log.yaml`. Without it the column stays `NULL`.
- **Deploy order does not matter.** Until DIAL Core reports the field, the column reads `NULL`. During a DIAL Core
  rollout, a call whose per-request key an older Core pod minted also reads `NULL`.
- **Rows ingested earlier read `NULL`** until their blobs are re-ingested. ADAS never fills the column from
  `execution_path`: with an interceptor the path starts with the interceptor.
- **Rollback.** 0.24 does not declare the column, so it ignores it, and the column reads `NULL` on the rows 0.24
  ingests.

## Ingest refuses a mapped column the table lacks

Every ingest insert now asks ClickHouse to refuse a field the table has no column for (see
[`data-sync`](../openspec/specs/data-sync/spec.md), "Fail-fast startup validation against the table schema").
Nothing changes with schema validation on, the default: startup already refuses such a mapping.

- **With `SYNC_VALIDATE_SCHEMA=false`**, a column whose migration was skipped no longer disappears from the rows
  while their blobs are recorded as ingested. ClickHouse refuses the insert with `INCORRECT_DATA`, and each blob is
  parked in the failure ledger with the reason `rejected_by_server`. Apply the missing migration, then requeue the
  blobs with `POST /v1/data-sync/failures/retry`.
- **Rollback.** 0.24 drops such a field again without failing.

| Change | Effect | Action |
|---|---|---|
| `root_deployment` on `dial_usage_log` (ClickHouse `V19`, Postgres `V60`) | New nullable `deployment` column holds the deployment or route the client called; earlier rows read `NULL` | With ClickHouse migrations disabled, apply `V19` before starting the new build; with Postgres migrations disabled, apply `V60`; copy the entry into a custom mapping file |
| Ingest refuses a mapped column the table lacks | With schema validation off, such blobs are parked as `rejected_by_server` instead of ingested without the value | None by default; with validation off, apply the missing migration and requeue the blobs |
