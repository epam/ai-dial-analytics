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
  `SYNC_VALIDATE_SCHEMA=false` as well, nothing stops that start: rows are then written without the value, their
  blobs are recorded as ingested, and a query that reads the column, a wildcard included, fails until `V19` is
  applied. Re-ingest the days written before it. With `POSTGRES_MIGRATIONS_ENABLED=false`, apply `V60` by hand too:
  without it ingest fills the column, but no query surface knows it (`unknown field`), and nothing warns at startup.
- **Wildcard results gain a column.** `SELECT *` and CSV exports of `dial_usage_log` now include `root_deployment`;
  a client that reads columns by position must read them by name.
- **A custom mapping file needs the entry.** With `SYNC_MAPPING_FILE` set to your own copy, copy the
  `root_deployment` entry from `mapping/dial-usage-log.yaml`. Without it the column stays `NULL`.
- **Deploy order does not matter.** Until DIAL Core reports the field, the column reads `NULL`. During a DIAL Core
  rollout, a call whose per-request key an older Core pod minted also reads `NULL`.
- **Rows ingested earlier read `NULL`** until their blobs are re-ingested. ADAS never fills the column from
  `execution_path`: with an interceptor the path starts with the interceptor.
- **Rollback.** 0.24 does not declare the column, so it ignores it, and the column reads `NULL` on the rows 0.24
  ingests.

| Change | Effect | Action |
|---|---|---|
| `root_deployment` on `dial_usage_log` (ClickHouse `V19`, Postgres `V60`) | New nullable `deployment` column holds the deployment or route the client called; earlier rows read `NULL` | With ClickHouse migrations disabled, apply `V19` before starting the new build; with Postgres migrations disabled, apply `V60`; copy the entry into a custom mapping file |
