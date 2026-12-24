# Proposal

## Why

A source table materialized without a `version_column` can never get one: `PATCH /v1/tables/{name}/schema` has no member
for it, `POST` on that path is 409 once the table is `ACTIVE`, and a catalog import refuses the difference. So a bundle
whose `sessions` table declares `version_column: "_updated_at"` cannot update an installation whose `sessions` stores
none. The only ways out are editing the bundle, which leaves the table unscannable, or deleting the table with its rows
and everything that depends on it. Yet the value is catalog metadata, and the column it names already exists.

## What Changes

- `PATCH /v1/tables/{name}/schema` accepts `version_column` on an `ACTIVE` source that stores none. The name is held to
  the rules `POST .../schema` applies. No ClickHouse `ALTER` runs for it and no row changes.
- The stored value sent again is a no-op. Changing it to another column, or clearing it, stays refused: positions already
  recorded over the old column would skip or repeat rows.
- An `OVERWRITE` import applies the same case, reported as a new `update_schema` change. Any other `version_column`
  difference still makes the entry `FAIL`. A failed import restores the table to having none.
- Declaring the column bumps the `generation` of the enrich pipelines that read the table, as a rename of it does.
- The import preview reports a new `scan_start` effect for each enabled enrich pipeline that starts reading the table
  because of the change. For an `llm` pipeline that means model calls over the table's whole history.
- Out of scope: `identity_column`. It stays fixed after materialization, because it also decides whether the table's
  enrichments are physically laid out aligned with it.

No breaking change: a request or bundle accepted today behaves the same.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `table-management`: new requirement for declaring the version column of a materialized source.
- `catalog-export-import`: "Updating an existing object" applies a missing `version_column` and reports `scan_start`;
  "Best-effort compensation" reverts it.
- `enrichment-registry`: new requirement that a first declaration signals the reading pipelines as a repoint does.

## Impact

- API: one optional member on `PATCH /v1/tables/{name}/schema`; one new `changes[].op` value (`update_schema`) and one new
  `effects[].kind` value (`scan_start`) on the import responses. No new error code. `docs/openapi.json` is regenerated.
- Code: `PatchSchemaRequest`, `TableMapper`, `PatchInput`, `TableSchemaService`, `ScanMetadataRules`,
  `CatalogSchemaWriter`; in the import, `ObjectDiff`, `CatalogImportPlanner`, `ImportTargetReader`, `ObjectUpdater`.
- Clients: one that switches exhaustively on `op` or `kind` must accept the new values. The Enrichment Runner contract
  does not change.
- Docs: `docs/catalog-promotion.md`, `docs/recommended-catalog/README.md`, `docs/release-0.25-upgrade.md`.
- No Flyway migration, configuration property or credential change: the catalog and its audit mirror already hold the
  column.
