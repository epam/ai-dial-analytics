## Why

DIAL Core now writes `root_deployment` on every analytics record: the deployment or route the client called in the
request that started the chain. That is an alias, a router, an application, a route or a model called directly.
Every record of one request carries the same value, including the calls an interceptor makes, the calls below them,
and a background Responses job's record:

```json
{"deployment": "m", "parent_deployment": "channel", "root_deployment": "tier",
 "execution_path": ["tier", "r1", "channel", "m"]}
```

These properties come from the producer's spec and tests, not from assumption:

- **It is not the first entry of `execution_path`.** With a global or per-deployment interceptor the path starts
  with the interceptor (`["i1", "m"]`, root `m`), and a call an interceptor makes itself does not contain the root at
  all (`guard`'s path `["i1", "i1", "guard"]`, root `m`).
- **Core omits it, never `null`,** when it answered the client's own call before it resolved the deployment or route
  (an unknown deployment, a role or consent refusal; the record has no `deployment` then either), and when the
  call's per-request key was minted by a Core version without the field. An application's call to an unknown
  deployment keeps the application as its root.
- **A route the client called is its own root.** An application's route has the application as its root.
- **Cost under the root is the sum of `deployment_price`.** `total_price` on alias, router and application records
  already includes the calls below them, so summing it by root counts a model call more than once.

ADAS persists only the columns its mapping declares, so today it drops the field during ingest. `dial_usage_log` can
group spend by the deployment that served each hop, but not by what the user called.

## What Changes

- Add one physical column to `dial_usage_log` with a new ClickHouse migration: `root_deployment`,
  `LowCardinality(Nullable(String))`. NULL means the producer reported no root. Rows ingested before this change read
  NULL until they are re-ingested.
- Register the column in the PostgreSQL catalog with a new catalog migration: type `string`, nullable, tag
  `deployment` (with `deployment`, `parent_deployment`, `execution_path` and the route columns), not sensitive, not
  heavy, ordinal after the current maximum.
- Map the column in `mapping/dial-usage-log.yaml` as a direct, nullable string from `root_deployment`. No new
  transform or deriver, and no configuration surface.
- The value is stored as reported. It is never derived from `execution_path`, `parent_deployment` or `deployment`,
  at ingest, in a migration, or at query time.

No breaking change:
- The column is additive and nullable.
- Existing queries, pipelines and dashboards keep working. A wildcard projection and a CSV export of
  `dial_usage_log` gain the column, so a client that reads columns by position must read them by name. With
  ClickHouse migrations and schema validation off, a query that reads the column fails until `V19` is applied.
- An ADAS upgraded ahead of DIAL Core stores NULL in the column.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`:
  - Gains a requirement that the producer-reported root deployment is persisted as reported, that a record without
    it stores NULL, and that it is not derived from the call path.
  - The table-provisioning requirement's column inventory adds `root_deployment` to the producer-optional direct set.
  - The fail-fast validation requirement notes the existing behaviour with validation off as a known exception to
    the disabled-checks rule: under the server default ClickHouse drops a mapped column the table lacks, so a
    skipped migration writes rows without the value and records their blobs as ingested. No behaviour changes.
- `table-management`: the "Seeded column nullability matches the physical table" requirement's list of nullable
  `dial_usage_log` columns adds `root_deployment`.

## Impact

- **ClickHouse:** a new migration `src/main/resources/db/migration/clickhouse/V19__dial_usage_log_root_deployment.sql`.
  It runs `ALTER TABLE … ADD COLUMN`, which changes metadata only. It doesn't touch the sort key or the partitioning.
- **Catalog:** a new migration `src/main/resources/db/migration/postgres/V60__seed_root_deployment_column.sql`. This
  surfaces the column through `/v1/queries` schema discovery, `/v1/tables/dial_usage_log`, SQL, Flight SQL and CSV
  export. No `/v1` endpoint contract changes.
- **Mapping:** one entry in `src/main/resources/mapping/dial-usage-log.yaml`. A deployment with a custom mapping file
  copies the entry to capture the column.
- **Startup validation:** `SchemaValidator` refuses the mapping until the DDL is applied. Operators who run with
  `clickhouse.migrations.enabled=false` must apply `V19` before they upgrade.
- **Tests:** updated column counts and lists in the mapping, schema-validator, query-model, discovery and
  table-management tests; an end-to-end ingest assertion.
- **Docs and local tooling:** `docs/column-tags.md` (the `deployment` tag row), a new
  `docs/release-0.24-upgrade.md` (the operator steps above) and `local_env/seed/seed_dial_usage_log.py`.
- **Not in scope:**
  - A backfill of historical rows, including one that takes the first entry of `execution_path`.
  - Root-deployment dimensions in the recommended catalog's rollups or in Grafana dashboards.
  - Row-level security keyed on the column.
