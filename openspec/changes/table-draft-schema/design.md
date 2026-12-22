# Design

## Context

See `proposal.md` for the motivation. What shapes the approach:

- The catalog can already hold a draft. A publish commits the columns and keys first and runs `CREATE TABLE` after, so a
  `FAILED` table carries a full schema with no ClickHouse table. `CatalogSchemaWriter.persistSchema` accepts a missing
  `ordering_key` or `grain_key`; only `TableSchemaCreationService.requireComplete` insists on them.
- Queries, discovery, row writes, exports, pipeline arming, relayout and the replication check all select `ACTIVE`
  tables, so stored columns on a `PENDING` table reach none of them.
- An earlier design had a draft `PUT .../schema` and a separate `POST .../materialize`. They were merged into today's
  atomic `POST .../schema`, which removed the durable draft.

## Goals / Non-Goals

**Goals:**

- Save, reload and replace a draft without touching ClickHouse.
- Keep the publish contract that existing clients, the catalog import and the OTLP sinks use.

**Non-Goals:**

- Editing an `ACTIVE` table as a draft and publishing the difference. That is a staged `PATCH`, a separate feature.
- Changing `name`, `type`, `write` or `source_table` of a draft. They stay fixed at create.
- Merging concurrent edits of one draft. The last save wins, as for every schema definition today.
- Per-author private drafts. A draft is visible to whoever may read the table.

## Decisions

### `PUT` on the existing schema resource

`PUT` replaces the draft, `POST` publishes, `PATCH` alters a live table. The body is `DefineSchemaRequest`, so a form
sends the same document to save and to publish.

- *`PATCH .../schema` on a `PENDING` table*: rejected. Its operations are column-level and it refuses keys, so it cannot
  express a draft's `ordering_key` or `grain_key`, and one verb would then alter a table or not depending on status.
- *`?dry_run` or `publish=false` on `POST`*: rejected. A forgotten flag would create the table and freeze its keys.
- *Columns on `POST /v1/tables` or `PUT /v1/tables/{name}`*: rejected. It would give columns a second home.

### Publishing keeps its body

`POST .../schema` still carries the complete schema. The author publishes what the form shows, not what was saved last
by someone else, and no existing client changes.

- *A body-less `POST .../materialize`*: rejected for now. It adds an endpoint and a second publish path, and can publish
  another author's later save. It can be added later without changing this contract.

### Incomplete is allowed, invalid is not

A draft save skips `requireComplete` and runs everything else: names, types, uniqueness, limits, keys that name declared
columns, TTL and scan-metadata rules. A key naming an undeclared column is 422 even in a draft.

- *Store any body and validate at publish*: rejected. `column_mapping` has typed, non-null, unique columns, so it would
  need a JSON draft column, a migration and a second representation in every read. It would also move each error from the
  edit that caused it to the publish.

The kind rule for the scan pair (`ScanMetadataRules.requireDeclarable`) sits inside `requireComplete` today and moves
out, so that both paths run it.

### Provenance columns are injected at publish only

An enrichment draft reads back exactly as sent. Injecting on save would put five columns in the author's form that they
did not add. A draft that declares some keeps them, and publish adds the rest as it does now.

### An omitted scan member clears the stored one

`persistSourceSchema` keeps a stored `identity_column`/`version_column` that the request omits, to protect a retry of a
`FAILED` table. With drafts, an author who removes the member and publishes would get it back, possibly naming a column
that is gone. Both verbs carry a whole schema, so both now replace the pair. A retry sends its full schema already.

### The status is checked under the row lock, and the publish re-asserts its schema

A publish spans two transactions: persist, then flip to `ACTIVE`, with the `CREATE` between them. The status check runs
before either and takes no lock, so a save can land in both gaps.

- The `CREATE` is rendered from what this publish wrote, which `persistSchema` returns. A re-read from the catalog could
  already be a later save.
- `persistSchema` checks "not materialized" again after `findForUpdate`. A save that waited out a publish gets 409.
- The flip locks the row, compares the stored schema with the one this publish persisted, and writes the published
  schema again if they differ, in the transaction that sets `ACTIVE`. If that write is refused (a policy added meanwhile
  names a column the schema lacks), the publish undoes its `CREATE` and fails, as it does for `table_busy`.

Alternatives:

- *Hold the row lock through the `CREATE`, as `PATCH` does*: rejected. The schema must survive a failed `CREATE`, so it
  would have to be written again after the rollback, and every other write to the table would wait on DDL.
- *A `MATERIALIZING` status*: rejected. It needs a migration, a new wire value and recovery after a crash.

### An enrichment is published over an `ACTIVE` source only

A source's columns used to appear in the catalog only at publish, so an enrichment could not find its grain column
before. Now a draft source has columns that the next save may drop or retype, and the guard that protects a keyed column
runs only in `PATCH`. Drafting the enrichment stays allowed; publishing it is 409 until the source is `ACTIVE`, which is
terminal.

- *Guard the source's draft saves against its published enrichments*: rejected. It would freeze part of a draft.

### The status does not change on save

A save on a `FAILED` table leaves it `FAILED`: the last publish did fail, and both states accept the same calls.

## Risks / Trade-offs

- [A caller who cannot see a column drops it on save] The spec already says a re-definition drops an omitted column the
  caller cannot see. A read-edit-save loop makes that more likely: a co-author without the clearance loses a colleague's
  sensitive draft column. → Kept as specified, and pinned by a scenario. The audit trail holds the previous draft, and
  the loss is limited to a table with no data.
- [Each save writes an audit revision with every column] → Accepted: it is the draft's history. Clients should save on an
  explicit action or a debounce, not on every keystroke.
- [Column order drifts when `tag_order` is set] `GET` then returns columns sorted by tag, and a save stores the order it
  receives. → Presentation only; it changes no behaviour before or after publish.
- [An enrichment draft goes stale when its source changes] A source column can be dropped while only a draft is keyed on
  it. → The next save or publish validates against the source as it is then, and answers 422.
- [An operator deletes a draft to unblock an import] The import refuses a `PENDING` table and says to delete it. → The
  behaviour is right; `docs/catalog-promotion.md` gains a note that it may be someone's draft.

## Migration Plan

Deploy as usual; there is no data change. On rollback, saved drafts stay as columns on `PENDING` rows. The earlier
version reads them and replaces them on publish.
