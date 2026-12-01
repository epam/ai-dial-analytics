## 1. Physical column

- [x] 1.1 Add `src/main/resources/db/migration/clickhouse/V19__dial_usage_log_root_deployment.sql`: one
  `ALTER TABLE dial_usage_log ADD COLUMN IF NOT EXISTS root_deployment LowCardinality(Nullable(String))`, appended
  (no `AFTER`). One-line header pointing at `openspec/specs/data-sync/spec.md`.
- [x] 1.2 Confirm that ClickHouse `V19` and PostgreSQL `V60` are the next free versions in their folders.

## 2. Catalog registration

- [x] 2.1 Add `src/main/resources/db/migration/postgres/V60__seed_root_deployment_column.sql`, modelled on
  `V49__seed_route_columns.sql`: one `column_mapping` row for `dial_usage_log`, `'string'`, `nullable TRUE`, tag
  `'deployment'`, `sensitive FALSE`, `heavy FALSE`, display name `Root deployment`, ordinal `46`. One-line header
  pointing at `openspec/specs/table-management/spec.md`. The description says: the deployment or route the client
  called in the request that started the chain (an alias, router, application, route or model); every row of one
  request has the same value, interceptor calls included; cost per root is the sum of `deployment_price` grouped by
  it, and summing `total_price` counts nested calls more than once; NULL when DIAL Core answered before resolving
  the deployment or route, when the row or the request's key comes from a Core version without the field, and on
  rows ingested before the column existed until they are re-ingested.

## 3. Mapping

- [x] 3.1 In `src/main/resources/mapping/dial-usage-log.yaml`, append `root_deployment` after `budget_assignment`:
  `source: root_deployment`, `kind: string`, `nullable: true`, with a short comment that the value is the producer's
  and never derived from `execution_path`. Update the header comment where it names the appended columns.

## 4. Tests

- [x] 4.1 `MappingFileLoaderTest`: the last column is `root_deployment`.
- [x] 4.2 `MappingEngineTest`: add `carriesTheReportedRootDeploymentAndNullWhenAbsent`, covering a reported root
  that differs from `deployment` and from every `execution_path` entry, an absent root with a non-empty
  `execution_path` (NULL), and a blank root (NULL). Extend `writesOnlyDeclaredColumnsInOrder` with the column.
- [x] 4.3 `SchemaValidatorTest.liveSchema()`: add `root_deployment` as `LowCardinality(Nullable(String))`.
- [x] 4.4 `DialUsageLogTestModel`: add the `root_deployment` catalog column.
- [x] 4.5 `QuerySchemaDiscoveryIntegrationTest` and `TableManagementIntegrationTest`: raise the `dial_usage_log`
  column, description and display-name counts by one; assert the column is under tag `deployment`; add
  `seededRootDeploymentColumnIsNullableDeploymentAttribute` for type, nullable, tag, sensitive, heavy and display
  name.
- [x] 4.6 Add `RootDeploymentIngestIntegrationTest`, modelled on `BudgetColumnsIngestIntegrationTest`: through the
  poller path, ingest a record with a root that differs from its `deployment`, an interceptor's call whose path does
  not contain its root, and a record without the field, and read `root_deployment` back from ClickHouse.
- [x] 4.7 Search `src/test` for any other count or list of `dial_usage_log` columns the new column changes (Flight
  SQL metadata, SQL `SELECT *`, CSV header, column-access tests) and update it.
- [x] 4.8 `local_env/seed/seed_dial_usage_log.py`: fill `root_deployment` on seeded rows, the same value on every
  row of one seeded request.

## 5. Docs

- [x] 5.1 `docs/column-tags.md`: add `root_deployment` to the `deployment` tag row (the deployment or route the
  client called; sum `deployment_price` under it).
- [x] 5.2 Confirm that no other doc needs an edit: `docs/configuration.md` (no property), `docs/heavy-columns.md`
  (not heavy), `docs/recommended-catalog/adas-catalog.json` and `grafana/` (out of scope).
- [x] 5.3 Start `docs/release-0.25-upgrade.md` with a `root_deployment` section and summary row: applying `V19`
  before the start and `V60` with migrations disabled, what happens with validation off as well, copying the entry
  into a custom mapping file, deploy order, earlier rows, rollback.
- [x] 5.4 Note in the `data-sync` fail-fast validation requirement, as a known exception to the disabled-checks rule,
  what a mapped column the table lacks does with validation off: under the server default ClickHouse drops it, and
  the blobs are recorded as ingested.

## 6. Verify

- [x] 6.1 Run `openspec validate add-root-deployment-column --strict`.
- [x] 6.2 Run the public-repo hygiene sweep (`.claude/skills/pr-ready/hygiene-sweep.pl`) over the branch.
- [x] 6.3 Run `./gradlew clean build`.
