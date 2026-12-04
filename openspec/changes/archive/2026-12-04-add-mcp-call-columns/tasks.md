## 1. Physical columns

- [x] 1.1 Add `src/main/resources/db/migration/clickhouse/V21__dial_usage_log_mcp_outcome.sql`: one `ALTER TABLE
  dial_usage_log` adding `mcp_outcome LowCardinality(Nullable(String))` and `mcp_error_code Nullable(Int64)`, both
  `IF NOT EXISTS`, appended after `response_upstream_id`. One-line header pointing at the `data-sync` spec.
- [x] 1.2 Confirm the numbers are still free on this branch: ClickHouse `V21`, PostgreSQL `V65` and `V66`, ordinals
  `48` and `49` (the next after `V20`, `V64` and ordinal `47`). Renumber all of them together if a merged change took
  one.

## 2. Catalog

- [x] 2.1 Add `src/main/resources/db/migration/postgres/V65__seed_mcp_outcome_columns.sql`, modelled on
  `V61__seed_response_upstream_id_column.sql`: two `column_mapping` rows, tag `'response'`, `nullable TRUE`,
  `sensitive FALSE`, `heavy FALSE`: `mcp_outcome` (`'string'`, `MCP outcome`, ordinal `48`) and `mcp_error_code`
  (`'long'`, `MCP error code`, ordinal `49`), with the descriptions the `table-management` requirement "The seeded MCP
  outcome columns" states. `ON CONFLICT DO NOTHING`.
- [x] 2.2 Add `src/main/resources/db/migration/postgres/V66__mcp_call_descriptions.sql`: one `UPDATE` per column that
  replaces the `mcp_method` and `mcp_tool_call_name` descriptions only where they still hold the `V6` text.

## 3. Deriver and mapping

- [x] 3.1 Add the `mcp-call` deriver to `DeriverRegistry` (and its Javadoc list): with sources `[mcp, request.body]`
  and `args.field` `method` or `tool`, read the member of the `mcp` object when the record has one and stop there;
  otherwise read `method`, or `params.name` when `method` equals `tools/call` case-insensitively, from the parsed
  body.
- [x] 3.2 Reject a `mcp-call` column whose `args.field` is missing or is not `method` or `tool` when the mapping
  loads (`MappingFileLoader` or `MappingEngine.CompiledColumn.of`), with a configuration error.
- [x] 3.3 In `src/main/resources/mapping/dial-usage-log.yaml`, switch `mcp_method` and `mcp_tool_call_name` to
  `derive: mcp-call` with `sources: [mcp, request.body]`, and append `mcp_outcome` (`source: mcp.outcome`, `kind:
  string`, `nullable: true`) and `mcp_error_code` (`source: mcp.error_code`, `kind: long`, `nullable: true`) after
  `response_upstream_id`. Update the header comment that names the appended columns and the derivers that read the
  bodies.

## 4. Tests

- [x] 4.1 `DeriverRegistryTest`: `mcp-call` reads `method` and `tool` from the object; does not read the body when the
  object lacks `tool`; falls back to the body without the object; takes `params.name` for `tools/call` (any case)
  only; yields nothing for a non-MCP body or no body.
- [x] 4.2 `MappingFileLoaderTest`: 44 columns, the last two are `mcp_outcome` and `mcp_error_code`; a `mcp-call`
  column with an unknown or missing `args.field` fails to load.
- [x] 4.3 `MappingEngineTest`: add one test per `data-sync` "Reported MCP call is persisted" scenario (success, JSON-RPC
  error with code, tool error, secured row without bodies, refused call, `prompts/get` from the object and from the
  body, object over body, producer without the field, non-MCP record, unknown outcome, non-integer error code).
  Extend `writesOnlyDeclaredColumnsInOrder`.
- [x] 4.4 `SchemaValidatorTest.liveSchema()` and `DialUsageLogTestModel`: add the two columns.
- [x] 4.5 `QuerySchemaDiscoveryIntegrationTest` and `TableManagementIntegrationTest`: raise the `dial_usage_log`
  column, description and display-name counts by two; add `seededMcpOutcomeColumnsAreNullableResponseAttributes`
  (metadata, tag grouping, `mcp_method`/`mcp_tool_call_name` still non-nullable under `request`) and
  `mcpCallDescriptionsAreReplacedUnlessEdited`.
- [x] 4.6 An end-to-end ingest test (extend `ResponseRecordIngestIntegrationTest` or add `McpCallIngestIntegrationTest`):
  through the poller path, ingest a secured `tools/call` record with `mcp` and no bodies, an error outcome with a
  code, a `500` with `mcp` and no outcome, an older record with only a request body, and a chat record, and read the
  four `mcp_*` columns back from ClickHouse.
- [x] 4.7 `local_env/seed/seed_dial_usage_log.py`: fill `mcp_outcome` and `mcp_error_code` on some MCP rows (mostly
  `success`, some `tool_error`, some `error` with invented codes), NULL elsewhere.

## 5. Docs

- [x] 5.1 `docs/column-tags.md`: add `mcp_outcome` and `mcp_error_code` to the `response` tag row, and say that a
  failed tool call often answers `200`, so failures are counted by `mcp_outcome` together with `success`.
- [x] 5.2 `docs/release-0.25-upgrade.md`: describe the two columns, that secured MCP rows now have `mcp_method` and
  `mcp_tool_call_name` with an updated DIAL Core, that `mcp_tool_call_name` is now set for `tools/call` only, that
  `V21` must be applied first when migrations are disabled, and the mapping entries a custom `SYNC_MAPPING_FILE`
  needs.
- [x] 5.3 Confirm that no other doc needs an edit: `docs/configuration.md` (no property), `docs/heavy-columns.md` (not
  heavy), `docs/column-mapping.md` (lists derivers: add `mcp-call` if it lists them), Grafana dashboards (out of scope).

## 6. Verify

- [x] 6.1 Run `openspec validate add-mcp-call-columns --strict`.
- [x] 6.2 Run the public-repo hygiene sweep (`.claude/skills/pr-ready/hygiene-sweep.pl`) over the branch.
- [x] 6.3 Run `./gradlew clean build`.
