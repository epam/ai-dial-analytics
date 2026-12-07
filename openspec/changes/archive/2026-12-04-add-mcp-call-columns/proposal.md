## Why

DIAL Core now writes an `mcp` object on the analytics record of every MCP pass, secured or not, with or without
bodies, at the top level of the record:

```json
"mcp": {"method": "tools/call", "tool": "search", "outcome": "error", "error_code": -32602}
```

These properties come from the producer's code, tests and documentation:

- **`method`** is the JSON-RPC `method` of the request, when it is a string. Without one, the record has no `mcp`.
- **`tool`** is `params.name` of a `tools/call` (method compared case-insensitively), cut at 256 characters. Other
  methods have no `tool`, even when their `params` have a `name` (`prompts/get`).
- **`outcome`** is read from a `2xx` answer of at most 4 MiB that holds a JSON-RPC response, as plain JSON or as an
  event stream (the last message with `result` or `error`): `success`, `tool_error` (a `result` with
  `isError: true`) or `error` (a JSON-RPC `error`). It is omitted for a non-`2xx` answer, a `202` with no message, an
  answer that does not parse (a compressed one) or is larger than 4 MiB, for a record that is not secured and was
  written without bodies because the producer's log writer was behind, and for alias and router records.
- **`error_code`** is the integer JSON-RPC `error.code` of an `error` outcome, usually negative (`-32602`).
- Arguments, results, tool call ids and JSON-RPC error messages are never written.

ADAS has `mcp_method` and `mcp_tool_call_name` already, but derives them from `request.body`. A secured record (a
secured key, a secured subject, or a pass at, below or above an `analyticsSecured` deployment) has no body, so both
columns are empty for it, which is the gap the producer's change closes. And ADAS keeps no tool outcome at all: a tool
that failed usually answers `200`, so `success` counts it as a success, and the producer's documentation tells
consumers to count failures by `outcome` as well as by status.

## What Changes

- Add two physical columns to `dial_usage_log` with a new ClickHouse migration:
  - `mcp_outcome LowCardinality(Nullable(String))`, from `mcp.outcome`;
  - `mcp_error_code Nullable(Int64)`, from `mcp.error_code`.
  NULL means "no outcome reported". Rows ingested before this change read NULL until they are re-ingested.
- Register both in the PostgreSQL catalog with a new catalog migration: tag `response`, nullable, not sensitive, not
  heavy, display names `MCP outcome` and `MCP error code`, ordinals after the current maximum.
- Change how `mcp_method` and `mcp_tool_call_name` are filled, with no change to their physical type: through a new
  deriver, `mcp-call`, that reads the producer's `mcp` object when the record has one, and derives from
  `request.body` as today only when it has none. A secured MCP row from an updated producer then has its method and
  tool name.
- Align the request-body fallback with the producer's rule: `mcp_tool_call_name` is `params.name` of a `tools/call`
  only. **Behavior change:** a row of another method whose `params` have a `name` (such as `prompts/get`), ingested or
  re-ingested after this change, no longer stores that name in `mcp_tool_call_name`.
- Re-describe `mcp_method` and `mcp_tool_call_name` in the catalog with a new catalog migration, where the text the
  earlier migration seeded is unchanged.
- Leave `success` as it is: it stays derived from `response.status`.
- Document the columns in `docs/column-tags.md` and the 0.25 upgrade guide; fill them in the local seed script.

No breaking change: the columns are additive and nullable, the `mcp_*` columns keep their type, and no `/v1` contract
changes. An ADAS upgraded before DIAL Core keeps today's `mcp_method` and `mcp_tool_call_name` (apart from the
`tools/call` alignment) and stores NULL in the two new columns.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`:
  - Gains a requirement that the producer-reported MCP call is persisted: the outcome and error code as reported,
    the method and tool name from the `mcp` object with the request-body fallback.
  - The table-provisioning requirement's column inventory adds the two columns and moves `mcp_method` and
    `mcp_tool_call_name` to the reported-with-fallback set.
  - The closed deriver registry requirement adds the `mcp-call` deriver and no longer lists the two `mcp_*` columns
    under the JSON string extractor.
- `table-management`:
  - The "Seeded column nullability matches the physical table" requirement's list of nullable `dial_usage_log`
    columns adds the two columns.
  - Gains a requirement for the two seeded columns' catalog metadata, and for the re-described `mcp_method` and
    `mcp_tool_call_name`.

## Impact

- **ClickHouse:** `src/main/resources/db/migration/clickhouse/V21__dial_usage_log_mcp_outcome.sql`, two
  `ALTER TABLE … ADD COLUMN IF NOT EXISTS` (metadata only; sort key and partitioning untouched).
- **Catalog:** `postgres/V65__seed_mcp_outcome_columns.sql` and `postgres/V66__mcp_call_descriptions.sql`. The columns
  show up through `/v1/queries` schema discovery, `/v1/tables/dial_usage_log`, SQL, Flight SQL and CSV export.
- **Mapping:** `src/main/resources/mapping/dial-usage-log.yaml`: two mapped entries appended, and the two `mcp_*`
  entries switched to `derive: mcp-call`. A custom copy of the mapping (`SYNC_MAPPING_FILE`) keeps working, but keeps
  the body-only derivation until it is updated the same way.
- **Code:** the `mcp-call` deriver in `DeriverRegistry`; nothing else in ingest changes. No configuration property.
- **Startup validation:** `SchemaValidator` refuses the mapping until `V21` is applied; operators who run with
  `clickhouse.migrations.enabled=false` apply it before they upgrade.
- **Tests:** column counts and lists in the mapping, schema-validator, query-model, discovery and table-management
  tests; deriver and mapping tests; an end-to-end ingest test.
- **Docs and local tooling:** `docs/column-tags.md`, `docs/release-0.25-upgrade.md`, `local_env/seed/seed_dial_usage_log.py`.
- **Not in scope:**
  - Deriving an outcome from the response body of a record without `mcp.outcome` (older producers, a writer that was
    behind): see `design.md`.
  - Folding the MCP outcome into `success`.
  - A backfill of historical rows.
  - MCP failure panels in the shipped Grafana dashboards or rollups in the recommended catalog.
  - Limiting the request-body fallback of `mcp_method` to MCP rows.
