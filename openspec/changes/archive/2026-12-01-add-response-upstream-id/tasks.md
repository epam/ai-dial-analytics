## 1. Physical column

- [x] 1.1 Add `src/main/resources/db/migration/clickhouse/V19__dial_usage_log_response_upstream_id.sql`: one
  `ALTER TABLE dial_usage_log` adding `response_upstream_id LowCardinality(Nullable(String))` with `IF NOT EXISTS`,
  appended after `budget_assignment`. One-line header pointing at the `data-sync` spec.
- [x] 1.2 Confirm that the numbers are free on this branch: ClickHouse `V19`, PostgreSQL `V60` and `V61`, ordinal `46`.
  They are the next numbers after `V18`, `V59` and ordinal `45`. Another unmerged change may claim the same numbers;
  the one that merges second renumbers its migrations, because Flyway refuses an out-of-order migration.

## 2. Catalog

- [x] 2.1 Add `src/main/resources/db/migration/postgres/V60__seed_response_upstream_id_column.sql`, modelled on
  `V59__seed_budget_columns.sql`: one `column_mapping` row, `'string'`, `nullable TRUE`, tag `'response'`,
  `sensitive FALSE`, `heavy FALSE`, display name `Response upstream id`, ordinal `46`. The description states when the
  value is NULL, that pre-existing rows read NULL, and what the value means for a request sent to a translator.
- [x] 2.2 Add `src/main/resources/db/migration/postgres/V61__budget_outcome_description.sql`: an `UPDATE` that replaces
  the `budget_outcome` description only where it still holds the text `V59` seeded, so an operator's edit stays.

## 3. Mapping

- [x] 3.1 In `src/main/resources/mapping/dial-usage-log.yaml`, append `response_upstream_id` after `budget_assignment`
  (`source: response.upstream_id`, `kind: string`, `nullable: true`) and update the header comment that names the
  appended columns. `response_upstream_uri` is unchanged.

## 4. Tests

- [x] 4.1 `MappingFileLoaderTest`: 41 columns, the last is `response_upstream_id`.
- [x] 4.2 `MappingEngineTest`: add `carriesTheReportedUpstreamIdAndNullWhenNoneWasReported` (id with uri, id only, uri
  only, neither, blank, verbatim) and `ingestsTheRecordsOfFailedRequestsThroughTheFallbacks` (a refusal before the
  deployment is resolved, no upstream left, a broken stream, an enforce-mode budget refusal). Extend
  `writesOnlyDeclaredColumnsInOrder`.
- [x] 4.3 `SchemaValidatorTest.liveSchema()` and `DialUsageLogTestModel`: add the column.
- [x] 4.4 `QuerySchemaDiscoveryIntegrationTest` and `TableManagementIntegrationTest`: raise the `dial_usage_log` column,
  description and display-name counts by one; add `seededUpstreamIdColumnIsNullableResponseAttribute` and
  `budgetOutcomeDescriptionDoesNotClaimRefusedRequestsHaveNoRow`.
- [x] 4.5 Add `ResponseRecordIngestIntegrationTest`: through the poller path, ingest records with an id and an
  endpoint, an id only, an endpoint only, neither and a blank id, and the records of a refusal, an exhausted upstream
  list, a broken stream and a budget refusal beside an answered one, and read the columns back from ClickHouse.
- [x] 4.6 `local_env/seed/seed_dial_usage_log.py`: fill `response_upstream_id` on some rows, and drop the comment that
  says a refused request has no row.

## 5. Docs

- [x] 5.1 `docs/column-tags.md`: add the column to the `response` tag row and say that failed requests have rows.
- [x] 5.2 `docs/release-0.24-upgrade.md`: describe the column and the failed-request rows under "What else is new".
- [x] 5.3 Confirm that no other doc needs an edit: `docs/configuration.md` (no property), `docs/heavy-columns.md` (not
  heavy). `docs/release-0.23-upgrade.md` describes the release it shipped with and stays.

## 6. Verify

- [x] 6.1 Run `openspec validate add-response-upstream-id --strict`.
- [x] 6.2 Run the public-repo hygiene sweep (`.claude/skills/pr-ready/hygiene-sweep.pl`) over the branch.
- [ ] 6.3 Run `./gradlew clean build`.
