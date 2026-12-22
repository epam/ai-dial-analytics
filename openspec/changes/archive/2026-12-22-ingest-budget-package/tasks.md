# Tasks

## 1. Budget package column

- [x] 1.1 Confirm the numbers are still free on the base branch: ClickHouse `V24`, PostgreSQL `V71`, ordinal
  `57`. If any is taken, renumber this change's files and their mentions in the docs and tests together. Verify by listing
  both migration folders.
- [x] 1.2 Add `src/main/resources/db/migration/clickhouse/V24__dial_usage_log_budget_package.sql`: one
  `ALTER TABLE dial_usage_log ADD COLUMN IF NOT EXISTS budget_package LowCardinality(Nullable(String))`, with a one-line
  header linking `openspec/specs/data-sync/spec.md`. Verify it applies in the integration test container.
- [x] 1.3 Add `src/main/resources/db/migration/postgres/V71__budget_package_column_and_outcome_description.sql`, modelled on
  `V68__seed_cost_object_columns.sql`: `string`, nullable, tag `cost`, not sensitive, not heavy, display name
  `Budget package`, ordinal 57, `ON CONFLICT (table_name, source_name) DO NOTHING`, and the description "The seeded
  budget package column" requires. Verify with `TableManagementIntegrationTest`.
- [x] 1.4 `src/main/resources/mapping/dial-usage-log.yaml`: append `budget_package` (`spending_limits.package`, `string`,
  nullable) at the end with a short comment on when it is NULL. Add `V24` to the header comment's list, and change
  "NULL in all five" in the spending-limits comment to cover the sixth column. Verify the mapping loads and startup
  schema validation passes.
- [x] 1.5 `MappingFileLoaderTest` (column count 51 → 52, `budget_package` last), `SchemaValidatorTest.liveSchema()` and
  `DialUsageLogTestModel`: add the column. Verify the unit tests pass.
- [x] 1.6 `MappingEngineTest`: extend the spending-limits tests with the scenarios of "Reported budget package is
  persisted" (paid, exhausted, no package, blank), assert NULL where the object is absent or the mode is `off`, and add
  the column to `writesOnlyDeclaredColumnsInOrder`. Verify the tests pass.
- [x] 1.7 `BudgetColumnsIngestIntegrationTest`: report `package` on the assigned-budget and exhausted records, leave it
  out of the self-applying one, add the column to the `budget(...)` helper, and rename the test and comments that say
  five columns. Verify the rows read back from ClickHouse as the spec states.
- [x] 1.8 `SensitiveColumnIngestIntegrationTest`: with `none`, a row that reports both keeps `budget_package` and stores
  NULL in `budget_policy`. Verify the test passes.
- [x] 1.9 `TableManagementIntegrationTest` and `QuerySchemaDiscoveryIntegrationTest`: raise the `dial_usage_log` column,
  description and display-name counts by one, assert the column's metadata and description, and assert that a caller
  without `TABLE_SENSITIVE` sees `budget_package` and can group by it, while `budget_policy` is an unknown field.
  Check that `FlightMetadataAuthIntegrationTest` needs no new entry in its sensitive list. Verify the tests pass.
- [x] 1.10 `local_env/seed/seed_dial_usage_log.py`: set `budget_package` (an invented name such as `engineering`) on
  most budget rows, refused ones included, leave some NULL, and set NULL on the MCP rows. Verify the seed script runs.
- [x] 1.11 `docs/column-tags.md`: add `budget_package` to the `cost` row. Verify it agrees with the catalog seed.
- [x] 1.12 Release upgrade guide (`docs/release-0.25-upgrade.md` if the change ships in 0.25, otherwise the next
  release's): the ClickHouse and PostgreSQL migrations with their order when migrations are off, the entry a custom
  `SYNC_MAPPING_FILE` needs, and a row for cost consumers. The row says to sum `deployment_price` by `budget_package`
  over `paid` rows and keep the NULL group, that the column is visible to every reader, so a package should not be named
  after a person, and that it stays NULL with a DIAL Core that does not report the field. Verify the guide agrees with
  the specs.

## 2. Budget outcome description

- [x] 2.1 Extend `src/main/resources/db/migration/postgres/V71__budget_package_column_and_outcome_description.sql` with an
  `UPDATE` guarded by the exact text `V62__budget_outcome_description.sql` wrote, changing the meaning of `exhausted` to
  "the budget that would pay, or a spending cap, was used up", saying that a cap not attached to a budget is reported in
  `enforce` mode only, and listing every `no_budget` case. Name the update in the file's one-line header. Verify with 2.2.
- [x] 2.2 Add a migration test on a throwaway database (`MigrationDatabase`, shared with the other description
  tests), migrating to `V70` and then `V71`: the text `V62` wrote is replaced, and an edited description is kept. Extend
  `budgetOutcomeDescriptionDoesNotClaimRefusedRequestsHaveNoRow` to assert the cap wording. Verify the tests pass.
- [x] 2.3 Release upgrade guide: name `V71` and the corrected meanings of `exhausted` and `no_budget`. Verify it agrees with
  the spec.

## 3. Verify

- [x] 3.1 Confirm `docs/configuration.md` needs no change (no property is added), and that
  `docs/recommended-catalog/adas-catalog.json` is unchanged.
- [x] 3.2 Run `perl .claude/skills/pr-ready/openspec-validate.pl ingest-budget-package` and
  `./gradlew test --tests '*DeltaSpecStructureTest'`. Verify both pass.
- [x] 3.3 Run `.claude/skills/pr-ready/hygiene-sweep.pl` over the branch. Verify it reports no hit that needs a fix.
- [x] 3.4 Run `./gradlew clean build`. Verify it passes.

## Workflow follow-up

- `spending_limits.package` matches the producer's merged `analytics-log` spec. Re-check it once the producer releases it.
- Archive the change after review.
