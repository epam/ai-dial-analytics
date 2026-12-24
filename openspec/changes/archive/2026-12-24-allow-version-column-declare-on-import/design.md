# Design

## Context

See `proposal.md` for the motivation. What shapes the approach:

- `version_column` is one column of the PostgreSQL row `table_definition`. Every reader resolves it per request through
  `ScanSourceMetadata`, which refuses a source lacking it or `identity_column`.
- Every `upsert_by_key` table is created with a physical `_updated_at`, and import refuses a different `write` mode, so a
  bundle naming `_updated_at` names a column the target has.
- Three kinds of position are values on the version column's axis: signed scan cursors held by callers, an aggregate's
  stored cursor, and an enrich pipeline's materialized mark. None carries the column's name.
- Import applies table changes through `TableSchemaService.applyPatch`, in both the validation pass and the apply.

## Goals / Non-Goals

**Goals:** one write path for the endpoint and the import, and an import that can be undone.

**Non-Goals:** `identity_column`; moving from one version column to another; a public way to clear the value.

## Decisions

### Only a missing value can be set

With no version column the source was never scannable, so no position over it exists and none can be invalidated. Replacing
a value breaks that: a cursor recorded over the old column would be compared with the new one, silently skipping or
repeating rows, and ADAS cannot reach the cursors callers hold.

*Rejected:* allowing any change and resetting positions. It re-runs `llm` pipelines and still misses caller-held cursors.

### The endpoint gets the member, and import uses it

`PatchInput` gains a version-column change; `TableSchemaService` decides it under the row lock it already takes. An operator
can then repair one table without a bundle.

*Rejected:* an import-only write, a second path past the endpoint's validation. *Rejected:* a Flyway migration that fills
the value for every eligible table. It would start pipelines on installations nobody previewed, and it cannot know that a
user-defined table was left without the pair on purpose.

### Validation is shared with define-schema

`ScanMetadataRules.validateSource` already holds the rules. Its version half is extracted so that both callers use it, the
patch passing the visible columns as the request leaves them. The post-request version name also feeds the existing check that
refuses marking a cursor column `sensitive`. A drop of the declared column needs no rule of its own: the column is
no longer among the declared ones.

The value names a physical column, as in `POST .../schema` and as `ttl.column` does, not an exposed name.

### The generation bump reuses the repoint hook

A `CatalogSchemaWriter` method of its own stores the value and calls `onVersionColumnRepointed`, in the patch's
transaction, and the rollback uses it to clear the value. The affected set, log cause and audit parent are those of a rename. A no-op declaration skips the write and the hook.

### The import reports the scan start, and does not prevent it

An `llm` pipeline without `inputs` can be enabled over an unscannable source, because the arm gate checks scannability only
for a declared source. Its scans fail until the column is set, then begin at the start of the table. `scan_start` names
such pipelines before anything is applied.

`ImportTargetReader` loads the enrich pipelines that read each bundle table, by the same rule as the hook: those declaring
it as input, and those declaring none whose target is an enrichment of it. A pipeline the same bundle re-declares is judged
for `scan_start` by the read source it is left with, since tables are updated before pipelines.

*Rejected:* disabling those pipelines on import. Import keeps an enrich pipeline's `enabled` state everywhere else, and the
operator can disable one before importing. *Rejected:* folding it into `generation_bump`, which does not suggest a cost.

### Revert clears through an internal operation

The public patch refuses to clear, so `TableSchemaService` gets a separate method, not reachable from a request body, that takes
the value to clear, does nothing if another is stored, and calls the hook. `ObjectUpdater.revertTable` runs it first:
dropping a column the same import added is refused while `version_column` names it.

## Risks / Trade-offs

- [An enabled `llm` pipeline starts over the whole table and costs model calls] → `scan_start` in the preview, and a step
  in the promotion docs. A direct `PATCH` has no preview; the API description says so.
- [The declared column is not monotonic or was backdated] → The same caller's promise as at define time. `_updated_at` is
  stamped by the platform.
- [Existing rows of a column added in the same patch share one default value] → Paging stays correct, because the identity
  column breaks ties.
- [A bundle edited to leave `version_column` out fails once the target has one] → The error names the field; the docs say to import
  the unedited bundle.
- [A pipeline is armed over the table between the declaration and a rollback] → Its scans are refused again after the
  rollback. Compensation is best effort, and re-running the import restores the column.

## Migration Plan

Deploy, then preview and import the unedited bundle with `OVERWRITE`. No data or schema migration. A rollback of the service
keeps the stored value, which earlier versions already read.
