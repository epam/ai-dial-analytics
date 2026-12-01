## 1. Physical column

- [x] 1.1 Add `src/main/resources/db/migration/clickhouse/V20__dial_usage_log_response_upstream_id.sql`: one
  `ALTER TABLE dial_usage_log` adding `response_upstream_id LowCardinality(Nullable(String))` with `IF NOT EXISTS`,
  appended after `root_deployment`. One-line header pointing at the `data-sync` spec.
- [x] 1.2 Confirm that the numbers are free on this branch: ClickHouse `V20`, PostgreSQL `V61` and `V62`, ordinal `47`.
  They are the next numbers after `V19`, `V60` and ordinal `46`. Flyway refuses an out-of-order
  migration, so a new version must be higher than every applied one.

## 2. Catalog

- [x] 2.1 Add `src/main/resources/db/migration/postgres/V61__seed_response_upstream_id_column.sql`, modelled on
  `V59__seed_budget_columns.sql`: one `column_mapping` row, `'string'`, `nullable TRUE`, tag `'response'`,
  `sensitive FALSE`, `heavy FALSE`, display name `Response upstream id`, ordinal `47`. The description states when the
  value is NULL, that pre-existing rows read NULL, and what the value means for a request sent to a translator.
- [x] 2.2 Add `src/main/resources/db/migration/postgres/V62__budget_outcome_description.sql`: an `UPDATE` that replaces
  the `budget_outcome` description only where it still holds the text `V59` seeded, so an operator's edit stays.

## 3. Mapping

- [x] 3.1 In `src/main/resources/mapping/dial-usage-log.yaml`, append `response_upstream_id` after `root_deployment`
  (`source: response.upstream_id`, `kind: string`, `nullable: true`) and update the header comment that names the
  appended columns. `response_upstream_uri` is unchanged.
- [x] 3.2 Add the `starts-with` operator to `RecordMatcher` and, in `src/main/resources/mapping/rate-analytics.yaml`, the
  condition `response.status` `starts-with` `2`, so a rate call that failed or was refused is not stored as a rating.

## 4. Tests

- [x] 4.1 `MappingFileLoaderTest`: 42 columns, the last is `response_upstream_id`.
- [x] 4.2 `MappingEngineTest`: add `carriesTheReportedUpstreamIdAndNullWhenNoneWasReported` (id with uri, id only, uri
  only, neither, blank, verbatim) and `ingestsTheRecordsOfFailedRequestsThroughTheFallbacks` (a refusal before the
  deployment is resolved, no upstream left, a broken stream, an enforce-mode budget refusal). Extend
  `writesOnlyDeclaredColumnsInOrder`.
- [x] 4.2a `RecordMatcherTest` (`starts-with` on a status class) and `BlobIngestorTest` (a rate POST answered 200 lands in
  `rate_analytics`; one answered 500, one 404 and one with no status land in `dial_usage_log` only).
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
- [x] 5.2 `docs/release-0.25-upgrade.md`: describe the column and the failed-request rows in their own sections.
- [x] 5.2a `docs/column-mapping.md`: list `starts-with`. State, in `docs/column-tags.md` and the upgrade guide, that a broken
  stream keeps a successful status and how to spot it, that the shipped Grafana dashboards count failed requests, and
  that a custom `rate-analytics.yaml` needs the status condition.
- [x] 5.3 Confirm that no other doc needs an edit: `docs/configuration.md` (no property), `docs/heavy-columns.md` (not
  heavy). `docs/release-0.23-upgrade.md` describes the release it shipped with and stays.

## 6. Verify

- [x] 6.1 Run `openspec validate add-response-upstream-id --strict`.
- [x] 6.2 Run the public-repo hygiene sweep (`.claude/skills/pr-ready/hygiene-sweep.pl`) over the branch.
- [x] 6.3 Run `./gradlew clean build`.
