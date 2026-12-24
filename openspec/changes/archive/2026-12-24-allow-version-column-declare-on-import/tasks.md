# Tasks

## 1. Declare the version column through the schema patch

- [x] 1.1 Extract the version-column half of `ScanMetadataRules.validateSource` into a method both define-schema and the
  patch call, and update the class Javadoc and the drop messages that say no endpoint sets the pair. Verify that the
  existing define-schema tests pass unchanged.
- [x] 1.2 Add `version_column` to `PatchSchemaRequest` and `PatchInput`, and map it in `TableMapper` (null leaves it, blank is
  refused). Describe in the schema that it can be set once and that enabled pipelines over the table start scanning. Verify
  with a mapper test.
- [x] 1.3 In `TableSchemaService`, decide the member under the row lock: refuse an enrichment and a different stored value, treat
  the stored value as a no-op, and validate a new one against the visible columns after the request's own operations. Pass the
  resulting name to the `sensitive` check. Verify with `TableSchemaServiceTest` cases for each refusal and that no `ALTER`
  is executed.
- [x] 1.4 In `CatalogSchemaWriter`, store the value and call `onVersionColumnRepointed` once when it was set.
  Verify with `CatalogSchemaWriterTest`.
- [x] 1.5 Add the internal operation that clears a given version column, with the same hook. Verify that it does nothing when
  another value is stored.
- [x] 1.6 Integration tests in `TableManagementIntegrationTest` for every scenario of "Declare the version column of a
  materialized source", and in the enrich registry tests for both scenarios of "A first version column signals the
  pipelines that read the source". The first asserts that a scan refused before the patch succeeds after it.
- [x] 1.7 Run `./gradlew updateOpenApi`. Verify that `OpenApiDocumentSnapshotIntegrationTest` passes.

## 2. Apply it on import

- [x] 2.1 Add `PlannedChange.Op.UPDATE_SCHEMA` and `ImportEffect.Kind.SCAN_START` with their descriptions.
- [x] 2.2 In `ObjectDiff.table`, turn a stored null against a declared value on a source into an `update_schema` change, keep
  the refusal for every other difference, and update the class Javadoc. Verify with `CatalogImportOverwritePlannerTest`
  cases for null to value, value to another, value to null, and equal.
- [x] 2.3 Load the enrich pipelines reading each bundle table in `ImportTargetReader`, and report `generation_bump` and
  `scan_start` from them in the planner. Verify with planner tests: enabled, disabled, declared other input, and a table
  without `identity_column`.
- [x] 2.4 In `ObjectUpdater`, send the value in the one schema patch, and clear it first on revert. Verify with an
  integration test whose import adds the column, declares it and then fails on a later object.
- [x] 2.5 Integration tests in `CatalogTransferIntegrationTest`: a `sessions` table with rows and no version column takes the
  recommended bundle's value under `OVERWRITE`, keeps its rows, and is `SKIP` on the second run; `SKIP_IF_EXISTS` lists the
  change and applies nothing; an enabled pipeline that reads the table passes the validation pass.
- [x] 2.6 Run `./gradlew updateOpenApi` for the new enum values. Verify that the snapshot test passes.
- [x] 2.7 Docs: explain `update_schema` and `scan_start` in `docs/catalog-promotion.md`; in
  `docs/recommended-catalog/README.md`, say that a `sessions` table without a version column is updated by the unedited
  bundle; add a row to `docs/release-0.25-upgrade.md`. No configuration property changes, so `docs/configuration.md` is
  untouched. Verify that the links resolve.

## 3. Verification

- [x] 3.1 `perl .claude/skills/pr-ready/openspec-validate.pl allow-version-column-declare-on-import` exits 0, and
  `perl .claude/skills/pr-ready/hygiene-sweep.pl` reports no real hit on the added text.
- [x] 3.2 `./gradlew clean build` passes.

## Workflow follow-up

- Archive the change with `/openspec-archive-change` once the pull request is reviewed.
