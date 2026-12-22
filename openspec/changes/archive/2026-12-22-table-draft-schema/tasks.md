# Tasks

## 1. Make the shared write path safe for drafts

- [x] 1.1 In `CatalogSchemaWriter.persistSchema`, refuse an `ACTIVE` table (409 `conflict`) after `findForUpdate`. Verify
  with a `CatalogSchemaWriterTest` case that an `ACTIVE` row is refused and its columns are untouched.
- [x] 1.2 In `persistSourceSchema`, set `identity_column` and `version_column` from the request, clearing an omitted one.
  Update the comment there and the Javadoc of `ScanMetadataRules.validateSource`. Verify with an integration test that
  re-posts a `FAILED` source without the pair and reads both members back absent.
- [x] 1.3 Replace the publish's `markStatus(ACTIVE)` (both call sites) with one writer method that locks the row, compares
  the stored columns, keys, TTL and scan pair with the schema this publish persisted, writes that schema again if they
  differ, and sets `ACTIVE`. A refused rewrite undoes the `CREATE` like `TableBusyException` does. Verify with
  `TableSchemaCreationServiceTest` cases: no difference writes no column, a difference restores the published schema, a
  refused rewrite drops the table and marks it `FAILED`.
- [x] 1.4 Render the `CREATE` from the schema `persistSchema` returns instead of a re-read, and refuse to publish an
  enrichment whose source is not `ACTIVE` (409). Verify with unit tests and an integration test that publishes the
  source, then the enrichment.

## 2. Save a draft

- [x] 2.1 Move `ScanMetadataRules.requireDeclarable` out of `requireComplete`, and add
  `TableSchemaCreationService.saveDraft(name, input)`: 404, system guard, not-materialized guard, clearance for
  sensitive columns, the kind rule, `persistSchema`, read back. No completeness check, provenance injection, DDL or
  status change. Verify with unit tests, including that the DDL executor and the inspector are never called.
- [x] 2.2 Add `PUT /v1/tables/{name}/schema` to `TableController` (`replaceTableSchemaDraft`, `TABLE_MODIFY` on `name`, body
  `DefineSchemaRequest`). Update the Javadoc of `DefineSchemaRequest`, `TableStatus` and the controller, and point the
  409 message of `PATCH .../schema` at both verbs. Run `./gradlew updateOpenApi`. Verify that
  `EndpointAuthorizationCoverageTest` and `OpenApiDocumentSnapshotIntegrationTest` pass.
- [x] 2.3 Integration tests in a new `TableDraftSchemaIntegrationTest` for the scenarios of "Save a draft table schema" and "A
  draft schema may be incomplete but not invalid": source and enrichment drafts, replacement, clearing, publish after a
  draft, a save on `FAILED`, 409 on `ACTIVE` and on a system table, 404, each 422, and no ClickHouse table after a save.
- [x] 2.4 Integration tests for authorization (`SensitiveClearanceIntegrationTest`): the
  `modify` grant, 403 without it, 403 for a sensitive column without the clearance, and the hidden column dropped.
- [x] 2.5 Integration tests for policies and audit: `column_in_row_policy`, `column_in_column_policy`, a pruned list, and
  the activities of one save.
- [x] 2.6 Integration test for the concurrent save: hold the publish between its persist and its flip, save another
  schema, release it, and assert that the catalog columns match `system.columns`.

## 3. Readers and docs

- [x] 3.1 Reword the export refusal "is PENDING and has no schema yet" in `CatalogExportService` to say the table is not
  materialized. Verify in `TableDraftSchemaIntegrationTest` that a table with a saved draft is skipped as `pending`.
- [x] 3.2 Verify in `TableDraftSchemaIntegrationTest` that a table with a saved draft is absent from discovery and
  that a source's entity shows no column of a draft enrichment.
- [x] 3.3 Docs: name the draft save in `docs/column-tags.md` (tag, display name, description) and in
  `docs/enum-columns.md` (a draft's domain can still change); note in `docs/catalog-promotion.md` that a `PENDING` table
  may be a draft; add a row to `docs/release-0.25-upgrade.md` for the new endpoint and the cleared scan pair. No
  configuration property changes, so `docs/configuration.md` is untouched. Verify that the links resolve.

## 4. Verification

- [x] 4.1 `perl .claude/skills/pr-ready/openspec-validate.pl table-draft-schema` exits 0, and
  `perl .claude/skills/pr-ready/hygiene-sweep.pl` reports no real hit on the added text.
- [x] 4.2 `./gradlew clean build` passes.

## Workflow follow-up

- Archive the change with `/openspec-archive-change` once the pull request is reviewed.
