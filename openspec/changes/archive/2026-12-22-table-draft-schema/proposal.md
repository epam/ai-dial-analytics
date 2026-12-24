# Proposal

## Why

A table author cannot save unfinished work. `POST /v1/tables` stores only a table's identity, and the one call that
accepts columns and keys before the table exists, `POST /v1/tables/{name}/schema`, requires a complete schema and
creates the ClickHouse table in the same step. `PATCH /v1/tables/{name}/schema` answers 409 until then. So a UI has
nowhere to keep a draft: its columns live in the browser until the author publishes, and publishing freezes the keys.

## What Changes

- New `PUT /v1/tables/{name}/schema` saves the draft schema of a table that is not materialized yet (`PENDING` or
  `FAILED`). It replaces the stored columns and keys as one document, runs no ClickHouse DDL, leaves the status as it
  is and can be repeated. On an `ACTIVE` table it is 409.
- A draft may be incomplete: no columns, no `ordering_key`, no `grain_key`. What it does declare must be valid, by the
  rules publishing applies.
- `GET /v1/tables/{name}` returns the saved draft, and `column_count` on the list counts its columns. The response
  shape does not change.
- Publishing stays `POST /v1/tables/{name}/schema` with the complete schema in the body. The stored draft is not merged
  into it: what is sent is what is created.
- **Changed**: a `POST .../schema` that omits `identity_column` or `version_column` now clears the stored value. Before,
  it kept it, so a value removed from a draft would have come back at publish.
- **Fixed**: when another schema write lands while a publish is creating the table, the catalog now ends with the schema
  the table was created with. Before, it could end `ACTIVE` with columns ClickHouse does not have.
- **Changed**: publishing an enrichment is 409 while its source is not `ACTIVE`. A source's columns can now exist before
  the source does, and they may still change, so an enrichment created over them could be keyed on a column that is gone.
- Unchanged: a draft table is not queryable, writable, or exported, and no pipeline over it can be armed.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `table-management`: new requirements for saving a draft schema and for what a draft may leave out. "Define and
  materialize a table schema" changes for the omitted scan members and the concurrent write. The catalog, system-table,
  authorization, lock-wait and catalog-promotion requirements name the new endpoint where they list the schema
  endpoints.

## Impact

- API: one new operation, `PUT /v1/tables/{name}/schema` (`replaceTableSchemaDraft`), with the request body of
  `POST .../schema` and the table representation as its response. It requires `TABLE_MODIFY`, plus `TABLE_SENSITIVE` to
  declare a sensitive column. No new error code. `docs/openapi.json` is regenerated.
- Code: `TableController`, `TableSchemaCreationService`, `CatalogSchemaWriter`, `ScanMetadataRules`; the wording of one
  export refusal in `CatalogExportService`.
- Clients: the UI calls `PUT` to save and the existing `POST` to publish.
- Docs: `docs/column-tags.md`, `docs/enum-columns.md`, `docs/catalog-promotion.md`, `docs/release-0.25-upgrade.md`.
- No Flyway migration, configuration property or credential change: the catalog already stores a schema for a table that
  is not materialized.
