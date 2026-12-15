# Tasks

Group 3 adds the key uid, a field DIAL Core reports after the others, into group 2's migrations and mapping.

## 1. Alert on values replaced with a fallback

- [x] 1.1 `docs/column-mapping.md`: after the coercion paragraph, say that a coercion failure is not recorded in the
  failure ledger and give the alert rule on `sync_values_coercion_failures_total` (an increase over a window, by table,
  column and kind). Verify it agrees with the `data-sync` coercion requirement.
- [x] 1.2 Release upgrade guide: an operator row recommending the alert. Verify the guide passes the hygiene sweep.

## 2. API key id, router pick and cache writes per TTL

- [x] 2.1 Confirm the numbers are still free on this branch: ClickHouse `V23`, PostgreSQL `V70`, ordinals `52` and
  `54`–`56` (`53` is kept for `api_key_uid`). If a merged change took any of them, renumber them all together.
- [x] 2.2 Add `src/main/resources/db/migration/clickhouse/V23__dial_usage_log_api_key_selection_cache_ttl.sql`. It is
  one `ALTER TABLE dial_usage_log` with `ADD COLUMN IF NOT EXISTS` for `api_key_id LowCardinality(Nullable(String))`,
  `selection_router LowCardinality(Nullable(String))`, `selection_attempt Nullable(Int64)` and
  `cache_creation_tokens_by_ttl JSON`, with a one-line header linking `openspec/specs/data-sync/spec.md`. Verify the
  migration applies in the integration test container.
- [x] 2.3 Add `src/main/resources/db/migration/postgres/V70__seed_api_key_selection_cache_ttl_columns.sql`, modelled
  on `V68__seed_cost_object_columns.sql`, with the four `column_mapping` rows the `table-management` requirements
  state:
  - `api_key_id`: `string`, nullable, `principal`, sensitive, `API key`, ordinal 52
  - `selection_router`: `string`, nullable, `deployment`, `Router`, ordinal 54
  - `selection_attempt`: `long`, nullable, `deployment`, `Router attempt`, ordinal 55
  - `cache_creation_tokens_by_ttl`: `object`, not nullable, `token-usage`, `Cache creation tokens by TTL`, ordinal 56

  Use `ON CONFLICT DO NOTHING` and a one-line header linking `openspec/specs/table-management/spec.md`. Write the
  descriptions without the `api_key_uid` sentences (group 3 adds that column). Verify with `TableManagementIntegrationTest`.
- [x] 2.4 `src/main/resources/mapping/dial-usage-log.yaml`: append four entries:
  - `api_key_id`: `api_key.id`, `string`, nullable
  - `selection_router`: `selection.router`, `string`, nullable
  - `selection_attempt`: `selection.attempt`, `long`, nullable
  - `cache_creation_tokens_by_ttl`: `token_usage.prompt_tokens_details.cache_write_tokens_by_ttl`, `object`, not
    nullable

  Give each a short comment on when it is NULL or `{}`, and extend the header comment's list of appended columns
  with `V23`. Verify the mapping loads and startup schema validation passes.
- [x] 2.5 `MappingFileLoaderTest` (column count 46 → 50, the last four in order), `SchemaValidatorTest.liveSchema()`
  and `DialUsageLogTestModel`: add the four columns. Verify the unit tests pass.
- [x] 2.6 `MappingEngineTest`: one test per scenario of "Reported API key is persisted" (id only), "Reported router
  pick is persisted" and "Reported cache writes per TTL are persisted". Extend `writesOnlyDeclaredColumnsInOrder`.
  Verify the tests pass.
- [x] 2.6a `MappingEngine` and `Coercion`: read the `object` kind strictly (`Coercion.toObject`). A scalar or an array
  is a coercion failure counted under `sync.values.coercion.failures`, and blank text is absent. Cover it in
  `MappingEngineCoercionTest`. Verify the tests pass.
- [x] 2.7 Add `ApiKeySelectionCacheTtlIngestIntegrationTest`, modelled on `BudgetColumnsIngestIntegrationTest`.
  Through the poller path, ingest:
  - an API key row with a router pick and a `{"1h": 300, "5m": 200}` split;
  - a token caller row;
  - a router's own row;
  - a row from an older producer with none of the fields;
  - a row with an unseen TTL key.

  Read the columns back from ClickHouse. In a second test, a blob holding a scalar and an array split is ingested whole:
  both rows store `{}`, their other columns land, and nothing is recorded in the failure ledger. Read the TTLs through `POST /v1/queries/execute` with
  `json_extract_long(cache_creation_tokens_by_ttl, '1h')` in a `sum`, and through `POST /v1/queries/execute-sql`.
  Verify the test passes.
- [x] 2.8 `QuerySchemaDiscoveryIntegrationTest`, `TableManagementIntegrationTest` and
  `FlightMetadataAuthIntegrationTest`:
  - raise the `dial_usage_log` column, description and display-name counts;
  - assert the metadata, the tag grouping and the nullability of the four columns;
  - assert that `api_key_id` is absent for a caller without `TABLE_SENSITIVE` and that a DSL query naming it is
    refused as an unknown field.

  Verify the tests pass.
- [x] 2.9 `local_env/seed/seed_dial_usage_log.py`:
  - `api_key.id` on some rows (invented `keys/platform/app-a`-style names);
  - `selection` on some model rows (mostly attempt `1`, some fallbacks);
  - `cache_write_tokens_by_ttl` on some cache-writing rows, its buckets summing to at most `cache_write_tokens`.

  Verify the seed script runs.
- [x] 2.10 `docs/column-tags.md`: add `api_key_id` to `principal`, `selection_router`/`selection_attempt` to
  `deployment`, and `cache_creation_tokens_by_ttl` to `token-usage`, noting the `json_extract_long` read. Verify the
  doc agrees with the catalog seed.
- [x] 2.11 Release upgrade guide (`docs/release-0.25-upgrade.md` if the change ships in 0.25, otherwise the next
  release's): the migrations with their ordering when migrations are off, the mapping entries a custom
  `SYNC_MAPPING_FILE` needs, and consumer notes. The consumer notes cover:
  - attributing spend by `api_key_id`, sensitive, whatever the spending-limits mode;
  - the first-pick rate from `selection_attempt = 1`;
  - reading a TTL with `json_extract_long`, `{}` meaning no split;
  - that the columns stay NULL or `{}` with a DIAL Core that does not report the fields.

  Verify the guide passes the hygiene sweep.

- [x] 2.12 `data-sync`, "Sensitive columns can be excluded from ingest": name the `dial_usage_log` columns `none` leaves
  out, `api_key_id` and `api_key_uid` among them, in place of "`dial_usage_log` has no sensitive column". Extend
  `SensitiveColumnIngestIntegrationTest`: the default writes the key and cost object, `none` leaves them NULL, and a
  qualified `dial_usage_log.api_key_id` entry writes that column only. The upgrade guide's deploy step tells a
  deployment with a list or `none` to add the entries in the same deploy. Verify the test passes.

## 3. API key uid

- [x] 3.1 Extend `clickhouse/V23` with `ADD COLUMN IF NOT EXISTS api_key_uid LowCardinality(Nullable(String))` right
  after `api_key_id`, and `postgres/V70` with the `api_key_uid` row (`string`, nullable, `principal`, sensitive,
  `API key uid`, ordinal 53, with the description the "The seeded API key columns" requirement states). Add to the `api_key_id` description
  that `api_key_uid` tells apart two keys created under the same name. No separate migration pair. Verify the
  migrations apply.
- [x] 3.2 `mapping/dial-usage-log.yaml`: add `api_key_uid` (`api_key.uid`, `string`, nullable) right after
  `api_key_id`, and extend the header comment. Verify with `MappingFileLoaderTest` (count 51), `SchemaValidatorTest` and
  `DialUsageLogTestModel`.
- [x] 3.3 `MappingEngineTest` and `ApiKeySelectionCacheTtlIngestIntegrationTest`: the uid scenarios (an API-managed key,
  a config-file key without a uid, a blank uid, a token caller). Discovery, table and Flight tests: `api_key_uid` is
  sensitive and hidden without the clearance. Verify the tests pass.
- [x] 3.4 Seed script, `docs/column-tags.md` and the upgrade guide: add `api_key_uid`, and say that it tells apart two
  keys created under the same name, while `api_key_id` doesn't. Verify the doc agrees with the catalog seed.

## 4. Verify

- [x] 4.1 Confirm `docs/configuration.md` needs no change (no property is added) and `docs/heavy-columns.md` needs none
  (no column is heavy).
- [x] 4.2 Run `perl .claude/skills/pr-ready/openspec-validate.pl ingest-api-key-router-pick-cache-ttl` and
  `DeltaSpecStructureTest`. Verify both pass.
- [x] 4.3 Run `.claude/skills/pr-ready/hygiene-sweep.pl` over the branch. Verify it reports no hit.
- [x] 4.4 Run `./gradlew clean build`. Verify it passes.

## Workflow follow-up

- Hold archiving until the DIAL Core change merges, and re-check the field paths (`api_key.id`, `api_key.uid`,
  `selection.router`, `selection.attempt`, `token_usage.prompt_tokens_details.cache_write_tokens_by_ttl`) against the
  producer spec as merged.
- Archive the change after review.
