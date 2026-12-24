# Spec Delta

## MODIFIED Requirements

### Requirement: Updating an existing object

Under `resolution_policy=OVERWRITE` import SHALL compare each bundle table and pipeline that exists on the target as an ACTIVE user
table, or as a pipeline, with the target's full object (not the caller-visible `prev`), and SHALL derive from the difference the
changes listed below, each applied through the service the matching endpoint uses. An object with at least one change SHALL be
`UPDATE`; an object with none SHALL be `SKIP`, whatever it keeps, so a bundle re-imported under `OVERWRITE` converges and its
second run writes no revision. Every other planning rule applies to an `UPDATE` object as it does to a `CREATE` one: an object
depending on a refused object is `FAIL` (an updated enrichment whose bundled source is refused included), a PENDING or FAILED
existing table is `FAIL`, and a bundle table whose name is a system table on the target is `FAIL`.

The bundle's side SHALL be compared in the form the write paths store it, so a hand-edited bundle that leaves a default implicit
converges on its second run: a column's `nullable` left out resolves to its kind's default, a source's `write` left out is
`append`, a column's `description`, `display_name` and `tag` are trimmed with blank read as unset, enum values and `tag_order`
entries are trimmed, and an `aggregate` trigger's `kind` left out is `schedule`, any `kind` compared lowercased. `cardinality` SHALL
NOT be compared: it has one legal value and is not stored. A pipeline's members SHALL be compared as JSON values, an object as a
map, except `transform.outputs` and `transform.inputs`, whose entry order is stored and used (the output order is the composed
response schema's property order), so a bundle that only reorders them is a `redeclare` of that member.

A table SHALL change as follows, the columns matched by exposed `name`:

- its `description` and `tag_order` SHALL follow the bundle (`update_table`, through the `PUT /v1/tables/{name}` path);
- a column the bundle carries and the target lacks SHALL be added (`add_column`, through the `PATCH /v1/tables/{name}/schema` `add`
  operation), appended after the target's columns;
- a column's `description`, `display_name`, `tag` and `heavy` SHALL follow the bundle, and its `sensitive` flag SHALL follow it
  from `false` to `true` only (`update_column`, through the schema-patch `update` operation);
- a `version_column` the bundle declares and the target's source table stores none of SHALL be declared (`update_schema`, through
  the schema-patch `version_column` member);
- all of a table's column changes, and its `version_column`, SHALL be one schema patch, so their ClickHouse commands are one
  `ALTER`.

A table SHALL keep, and report under `not_applied`: a column the target has and the bundle lacks (`extra_column`), since an import
never drops a column; a column order that differs from the bundle's (`column_order`); a `sensitive` flag the bundle would clear
(`sensitive_loosening`), since an import never widens access to a column; and its target-owned `ttl` (`target_owned`, see
"Environment-specific values reported").

A pipeline whose declaration differs from the bundle's, once the target-owned members are taken from the target, SHALL be
re-declared from the bundle's `view=source` projection (`redeclare`, through the `PATCH /v1/pipelines/{name}` path), listing the
declaration members that change. An `enrich` declaration without `inputs` follows its target's parent, and SHALL be re-declared with
`inputs: []`, the patch's spelling of that, so a target declaring that parent as its source converges on it. Its `enabled` state SHALL be kept, except that an enabled `aggregate` pipeline SHALL be disabled
first (`disable`), because a declaration patch on an enabled aggregate is refused, and SHALL stay disabled (see "Pipelines are
imported disabled").

A difference no listed change reaches SHALL make the entry `FAIL`, naming the field and saying the object must be deleted and
re-imported or changed by hand: a column's `source_name`, `type`, `element_type`, `nullable` or enum values; a table's `type` or
`write`; `ordering_key`, `partition_by`, `grain_key`, `source_table` or `identity_column`; a `version_column`
the target stores that the bundle changes or leaves out; and a pipeline's `kind` or `target`. An object with a change SHALL also be `FAIL` when the target table holds a column hidden from the
caller, by sensitivity or by a column policy, or when the caller may not get the table, because the schema patch resolves the
caller's visible columns only; and a table update that adds a column SHALL be `FAIL` when a column policy limits the columns the
caller sees, since a column it adds could be hidden from the caller and the drop that reverts it on rollback could not name it. A
pipeline update SHALL be `FAIL` when the bundle's declaration names no member beside `name`, `kind` and `target` (a patch could not
clear the stored one), and when the target's declaration is an incomplete draft, which a rollback could not restore; the draft is
deleted and the bundle imported again instead. The update's privileges ("Import authorization") are checked before any of these
refusals, a refused object counting as one the import set out to update, so a caller lacking them is answered `403`.

What an entry reports of an existing object SHALL be the caller's view of it, never the full object the decisions use: for a
table the caller may not get, or a pipeline it may not read (`REGISTRY_READ`), `changes`, `not_applied` and `effects` SHALL be
empty and a refusal SHALL only say there is one; for a table with columns hidden from the caller, they SHALL be those of the
caller's view against the bundle without the hidden columns, and a refusal on a hidden column SHALL name neither its stored value
nor what differs.

Each object entry SHALL carry `changes[]`, `not_applied[]` and `effects[]`:

- `changes`: `{ op, name, fields }`, `op` one of `update_table`, `update_schema`, `add_column`, `update_column`, `disable` and `redeclare`, `name`
  the column for a column change, and `fields` the members that change;
- `not_applied`: `{ kind, name, reason }`, `kind` one of `extra_column`, `column_order`, `sensitive_loosening` and `target_owned`;
- `effects`: `{ kind, pipeline }`, consequences the import reports and does not act on. `kind` is one of `generation_bump`,
  `rebuild_from_zero`, `rearm_required`, `existing_rows_not_rederived` and `scan_start`, and `pipeline` names the pipeline affected:
  - a re-declaration bumps that pipeline's `generation` (`generation_bump`);
  - so does a change to an enrichment's columns or column descriptions, which bumps the generation of the pipeline targeting it
    when that is an `enrich` pipeline with an `llm` transform; a Class-1 (`sql`) pipeline re-resolves on each materialize and is
    not bumped, and a disabled draft whose output mapping does not derive keeps its generation;
  - so does an `update_schema` change of `version_column`, for each `enrich` pipeline whose read source is the table;
  - each enabled `enrich` pipeline whose read source is the table once the bundle's re-declarations are applied also starts
    scanning it from its beginning, when the table has an `identity_column` (`scan_start`): the table's scans were refused
    until now, and an `llm` pipeline calls its model for every row they return;
  - a re-declared `aggregate` rebuilds its target from zero (`rebuild_from_zero`);
  - an `aggregate` the import disabled must be re-armed (`rearm_required`);
  - a re-declared `enrich` pipeline leaves the rows it already wrote with their previous values until a backfill re-derives them
    (`existing_rows_not_rederived`).

Under `SKIP_IF_EXISTS` an existing object's `SKIP` entry SHALL carry the `changes`, `not_applied` and `effects` `OVERWRITE` would
give it and SHALL write none of them. Under `FAIL_IF_EXISTS`, and on `CREATE` entries, the three lists SHALL be empty.

#### Scenario: A new column and changed descriptions are applied

- **GIVEN** a target holding enrichment `usage_identity` and its `enrich` pipeline `usage-identity-live`, both from an earlier
  import of a bundle
- **WHEN** a later bundle adds a nullable column `client_version` to `usage_identity` and changes two column descriptions, and is
  imported with `resolution_policy=OVERWRITE`
- **THEN** the `usage_identity` entry is `UPDATE` with an `add_column` change for `client_version` and two `update_column` changes
  naming `description`, its result `status` is `updated`, and `GET /v1/tables/usage_identity` lists `client_version` last and
  the new descriptions

#### Scenario: A changed output expression re-declares an enrich pipeline in place

- **GIVEN** an enabled `enrich` pipeline `usage-identity-live` at generation 3
- **WHEN** a bundle whose declaration of it changes one `transform.outputs` expression is imported with `OVERWRITE`
- **THEN** the entry is `UPDATE` with a `redeclare` change naming `transform.outputs` and effects `generation_bump` and
  `existing_rows_not_rederived`, and afterwards the pipeline is still enabled, at generation 4, with the bundle's expression

#### Scenario: An enabled aggregate is disabled and left disabled

- **GIVEN** an enabled `aggregate` pipeline `sessions_rollup`
- **WHEN** a bundle changing its `filter` is imported with `OVERWRITE`
- **THEN** the entry carries the changes `disable` and `redeclare` and the effects `rebuild_from_zero` and `rearm_required`, and
  afterwards `GET /v1/pipelines/sessions_rollup` reports `enabled: false` with the bundle's `filter`

#### Scenario: A second run converges

- **WHEN** the same bundle is imported again with `OVERWRITE`
- **THEN** every entry is `SKIP`, no revision is written, and the response is `200` with `outcome` `completed`

#### Scenario: A column only the target has is kept

- **WHEN** a target table carries a column `local_note` the bundle's version lacks, and the bundle is imported with `OVERWRITE`
- **THEN** `local_note` still exists afterwards, and the entry carries a `not_applied` item of kind `extra_column` naming it

#### Scenario: Sensitivity is tightened, never loosened

- **WHEN** a bundle marks column `a` `sensitive: true` and column `b` `sensitive: false`, where the target has `a` not sensitive
  and `b` sensitive, and is imported with `OVERWRITE`
- **THEN** `a` is sensitive afterwards through an `update_column` change, `b` is still sensitive, and the entry carries a
  `not_applied` item of kind `sensitive_loosening` naming `b`

#### Scenario: A type change cannot be updated

- **WHEN** a bundle changes the `type` of an existing column and is imported with `OVERWRITE`
- **THEN** `/import/preview` reports the table entry `FAIL` naming the column and `type`, and `/import` is `422` with `error`
  `catalog_import_invalid`, writing nothing

#### Scenario: A changed pipeline target cannot be updated

- **WHEN** a bundle declares an existing pipeline with a different `target` and is imported with `OVERWRITE`
- **THEN** the pipeline entry is `FAIL` naming `target`

#### Scenario: A hidden column blocks an update

- **GIVEN** a caller without `TABLE_SENSITIVE` on a target table `t` that has a sensitive column
- **WHEN** the caller imports, with `OVERWRITE`, a bundle that changes `t`'s description
- **THEN** the `t` entry is `FAIL`, saying the update needs every column of `t` visible to the caller
- **AND WHEN** the bundle's `t` equals the target's
- **THEN** the `t` entry is `SKIP`

#### Scenario: The safe policy previews what OVERWRITE would do

- **WHEN** the bundle of "A new column and changed descriptions are applied" is imported with `SKIP_IF_EXISTS`
- **THEN** the `usage_identity` entry is `SKIP` and lists the `add_column` and `update_column` changes, and the target is unchanged

#### Scenario: Defaults left implicit converge

- **GIVEN** a target source table whose column `score` is stored `nullable: false` with description `points`
- **WHEN** a bundle declares `score` without `nullable`, with description `points ` and a blank `display_name`, leaves the table's
  `write` out, and is imported with `OVERWRITE`
- **THEN** the table entry is `SKIP` with no change

#### Scenario: An aggregate trigger without a kind converges

- **WHEN** a bundle declares an existing `aggregate` pipeline's trigger as `{"cron": ...}` with the target's cron, and is imported
  with `OVERWRITE`
- **THEN** the pipeline entry is `SKIP`

#### Scenario: Reordered outputs are re-declared

- **GIVEN** an `enrich` pipeline whose `transform.outputs` are `{summary, reasoning}` on the target
- **WHEN** a bundle carrying the same outputs as `{reasoning, summary}` is imported with `OVERWRITE`
- **THEN** the entry is `UPDATE` with a `redeclare` change naming `transform.outputs`

#### Scenario: A declaration following its parent converges on one declaring it

- **GIVEN** an `enrich` pipeline that declares `inputs: [usage_base]`, its target's parent source
- **WHEN** a bundle in which the pipeline leaves `inputs` out is imported with `OVERWRITE`, and then again
- **THEN** the first run re-declares it with a `redeclare` change naming `inputs`, and the second run is `SKIP` and leaves its
  `generation` unchanged

#### Scenario: A Class-1 pipeline is not reported bumped

- **WHEN** a bundle adds a column to an enrichment whose pipeline has a `sql` transform, and is imported with `OVERWRITE`
- **THEN** the table entry is `UPDATE` and its `effects` are empty

#### Scenario: An enrichment update over a refused source is refused

- **WHEN** an `OVERWRITE` bundle retypes a column of source `base` and changes a column description of its enrichment `sent`
- **THEN** both entries are `FAIL`, `sent`'s naming `source_table 'base'`

#### Scenario: A bare declaration or an incomplete draft is not updated

- **WHEN** a bundle declares an existing complete pipeline with only `name`, `kind` and `target`, or declares in full a pipeline
  that is an incomplete draft on the target, and is imported with `OVERWRITE`
- **THEN** the pipeline entry is `FAIL`, saying the declaration names no member, or that the target's is an incomplete draft

#### Scenario: A column added under a column policy is refused

- **GIVEN** a caller whose role on table `t` carries a column policy naming every column of `t`
- **WHEN** the caller imports with `OVERWRITE` a bundle adding column `x` to `t`
- **THEN** the `t` entry is `FAIL`, naming the column policy
- **AND WHEN** the bundle only rewords a column description of `t`
- **THEN** the `t` entry is `UPDATE`

#### Scenario: A table the caller may not get is reported without its differences

- **GIVEN** a caller holding `TABLE_CREATE` and no grant on table `t`, which has a sensitive column `s` of type `string`
- **WHEN** the caller previews with `SKIP_IF_EXISTS` a bundle retyping `s` and adding a column to `t`
- **THEN** the `t` entry has no `prev`, empty `changes` and `not_applied`, and the response names no stored type
- **AND WHEN** the caller previews the same bundle with `OVERWRITE`
- **THEN** the response is `403` with `error` `forbidden`, naming `TABLE_MODIFY`

#### Scenario: A missing version column is declared

- **GIVEN** a target `upsert_by_key` table `sessions` with rows, `identity_column` `client_session_id` and no `version_column`
- **WHEN** a bundle whose `sessions` differs only in declaring `version_column` `_updated_at` is imported with `OVERWRITE`, and
  then again
- **THEN** the first run is `UPDATE` with one `update_schema` change whose `fields` are `["version_column"]`, and `sessions` keeps
  its rows
- **AND** the second run is `SKIP`

#### Scenario: Another version column difference cannot be updated

- **WHEN** an `OVERWRITE` bundle declares a `version_column` other than the one the target's table stores, or leaves out the one it
  stores
- **THEN** the table entry is `FAIL` naming `version_column`, and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: A pipeline that starts scanning is reported

- **GIVEN** a target `sessions` without a `version_column` but with an `identity_column`, and an enabled `llm` pipeline
  `session-insights` that declares no `inputs` and targets an enrichment of `sessions`
- **WHEN** `/import/preview` runs with a bundle declaring `version_column` on `sessions`, under `OVERWRITE`
- **THEN** the `sessions` entry's `effects` list `generation_bump` and `scan_start` for `session-insights`
- **AND WHEN** `session-insights` is disabled
- **THEN** they list `generation_bump` alone
- **AND WHEN** it declares `inputs: ["dial_usage_log"]`
- **THEN** they list neither

#### Scenario: A scan start follows the read source the bundle declares

- **GIVEN** a target `sessions` without a `version_column` but with an `identity_column`, and an enabled `enrich` pipeline
  `session-insights` that targets an enrichment of `sessions`
- **WHEN** `/import/preview` runs under `OVERWRITE` with a bundle that declares `version_column` on `sessions` and re-declares
  `session-insights` from no `inputs` to `inputs: ["dial_usage_log"]`
- **THEN** the `sessions` entry's `effects` list `generation_bump` for `session-insights`, and no `scan_start`
- **AND WHEN** the bundle instead re-declares it from `inputs: ["dial_usage_log"]` to no `inputs`
- **THEN** they list `scan_start` for it, and no `generation_bump`, which its own entry carries

### Requirement: Best-effort compensation

`/import` SHALL apply each object as its own committed step and, on the first failure, SHALL delete what this import created and
revert what it updated, in reverse order (pipelines, then enrichments, then sources). Compensation is best effort, not a guarantee.

An updated pipeline SHALL be reverted by re-declaring its previous declaration, and an updated table by clearing the
`version_column` this import declared, then restoring its previous column metadata, then its previous `description` (none, when it had none) and `tag_order`, then dropping the columns this import
added, each step attempted even when an earlier one fails. Only once every pipeline and table is reverted SHALL a pipeline the
import disabled be enabled again, since arming runs the gate against its target, which a column the import added fails until it is
dropped. A revert that is refused or fails SHALL mark the entry `rollback_failed`; a reverted entry SHALL be `rolled_back`. A revert
of a re-declaration, or of a declared `version_column`, bumps the pipelines' `generation` once more. The `version_column` SHALL be
cleared only while it still holds the name this import declared. A schema patch SHALL count as applied as soon as it commits, so
a failure after the commit is still reverted.

Before deleting a table, import SHALL check that any pipeline targeting it was created by this import; otherwise it SHALL leave the
table and mark it `rollback_failed`. A crash mid-import, or a ClickHouse drop that succeeds before the catalog delete fails, MAY leave
orphans or a partly updated object; re-running the bundle with `SKIP_IF_EXISTS` SHALL recover a missing object, re-running it with
`OVERWRITE` SHALL also finish an update, and either SHALL refuse a left-behind PENDING or FAILED
table until it is published or deleted. Each created or updated object SHALL be written in its own audit revisions (table create, schema, table
update, pipeline patch) under the
importing user, and the import SHALL log one structured `catalog_import` event carrying an `import_id`, the bundle hash and the object
list. Every audit revision the import writes — creates, updates and compensation deletes and reverts alike — SHALL be tagged with that same `import_id`,
which the activity feed returns as `importId` (see the `audit-trail` capability), so what an import did, including what a crash
mid-import left behind, is recoverable from the feed and not only from the log.

#### Scenario: DDL failure on the second table

- **WHEN** ClickHouse DDL fails while creating the second table of a bundle
- **THEN** the first table is gone from both the catalog and ClickHouse, the `ImportResult` marks it `rolled_back`, and re-running
  with `SKIP_IF_EXISTS` after the cause is removed creates both

#### Scenario: DDL failure after an update

- **WHEN** an `OVERWRITE` import updates table `a`, adding column `x` and changing a description, and ClickHouse DDL then fails on
  the second table
- **THEN** `a` no longer has `x` and carries its previous description, no description when it had none, its entry is
  `rolled_back`, the `outcome` is `rolled_back`, and re-running with `OVERWRITE` after the cause is removed updates both

#### Scenario: A disabled aggregate is re-enabled after the tables are reverted

- **GIVEN** an `OVERWRITE` import that added column `cost` to `sessions` and disabled and re-declared the enabled aggregate
  `sessions_rollup` writing it
- **WHEN** a later step fails
- **THEN** compensation re-declares `sessions_rollup`'s previous declaration, reverts `sessions`, dropping `cost`, and only then
  enables `sessions_rollup` again

#### Scenario: A declared version column is reverted

- **GIVEN** an `OVERWRITE` import that added column `seen_at` to a source without a version column and declared it as its
  `version_column`
- **WHEN** a later step fails
- **THEN** the table has no `version_column` and no `seen_at` afterwards, and its entry is `rolled_back`

#### Scenario: Import revisions carry the import id

- **WHEN** an import completes and returns `import_id` `X`
- **THEN** every activity recorded for the objects it created or updated carries `importId` `X`
