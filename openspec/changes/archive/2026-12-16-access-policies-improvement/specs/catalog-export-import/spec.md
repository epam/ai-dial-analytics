## MODIFIED Requirements

### Requirement: Export authorization

Export SHALL require `REGISTRY_READ` at the endpoint, and SHALL check each selected table with the table-access evaluator for
`TABLE_GET`. With `include_access` true, both `/export` and `/export/preview` SHALL also require global `TABLE_GRANT`, checked after
`REGISTRY_READ` and before the selection is resolved, because the entries and the preview's `access` items disclose which provider
roles exist; a caller without it SHALL receive `403` with `error` `forbidden`, even when the selection names an unknown object.

A selected table, or one its closure reaches, that the caller may not get SHALL be `404` with `error` `not_found`; with no selection
such tables, and every object that needs one, SHALL be silently left out. `TABLE_GET` counts whether it is held directly or through
`TABLE_MODIFY`, globally or granted on the table; `TABLE_READ` alone does not imply it (see
[authentication](../authentication/spec.md)). A table definition is a management representation (see
[table-management](../table-management/spec.md)): every bundle table, whether it was selected, reached by the closure or exported
as part of everything, SHALL be exported with its complete column inventory, sensitive columns and their `sensitive` flags
included, whatever read-column policy applies to the caller's own reads of it. Columns are never dropped, and export SHALL NOT
refuse a table on account of its columns: it answers neither `sensitive_column_not_entitled` nor `column_not_entitled`. An
enrichment is gettable exactly when its source is, or through its own `modify` (see
[table-access-control](../table-access-control/spec.md)), so exporting everything includes the enrichments of every source the
caller may get, each exported whole as above. Without
`include_access` the bundle SHALL NOT carry access: no table's access entries — privileges, row policies or column policies — are
exported, whatever the caller holds, because access is each environment's own policy unless an export asks for it. When security is
not enforced, every check in this requirement SHALL be skipped.

#### Scenario: Sensitive column the caller cannot see

- **GIVEN** a table `t` with a sensitive column `s`, and a caller holding `REGISTRY_READ` and `get` on `t` whose only governing
  role's `columns` on `t` is `{ "selector": "non_sensitive" }`
- **WHEN** the caller exports `t`
- **THEN** the response is `200`, and the bundle's `t` carries `s` with `sensitive: true`

#### Scenario: Column hidden by a column policy

- **WHEN** a caller with `REGISTRY_READ` and `get` on `t`, whose only governing role's `columns` on `t` omits column `c`, exports `t`
- **THEN** the response is `200`, and the bundle's `t` carries `c`

#### Scenario: A policy-hidden column wins over a sensitive column in another table

- **WHEN** a caller exports a bundle in which table `t1` has a sensitive column its read-column policy excludes and table `t2` a
  column a column policy hides from it, whichever table is visited first
- **THEN** the response is `200`, and `t1` and `t2` travel with every column

#### Scenario: Table the caller cannot list

- **WHEN** the caller selects a table it may not get
- **THEN** the response is `404` with `error` `not_found`

#### Scenario: Read alone does not export a table

- **WHEN** a caller holding `REGISTRY_READ` and `read`, but not `get`, on `t` selects `t`
- **THEN** the response is `404` with `error` `not_found`
- **AND WHEN** a role the caller carries is granted `modify` on `t`
- **THEN** the response is `200`, and the bundle carries `t`

#### Scenario: Grants never exported

- **WHEN** a caller holding `TABLE_GRANT` exports, without `include_access`, a table that has access entries, row policies and column
  policies
- **THEN** the bundle carries no `access` member, and the table's entry carries none of them

#### Scenario: Exporting access needs TABLE_GRANT

- **WHEN** a caller holding `REGISTRY_READ` and `get` on `t`, but not `TABLE_GRANT`, calls `/export` or `/export/preview` for `t`
  with `include_access: true`
- **THEN** the response is `403` with `error` `forbidden`

#### Scenario: The TABLE_GRANT check precedes the selection

- **WHEN** a caller holding `REGISTRY_READ` but not `TABLE_GRANT` exports `{ "type": "pipeline", "name": "does_not_exist" }` with
  `include_access: true`
- **THEN** the response is `403` with `error` `forbidden`, not `404`

#### Scenario: Security mode none

- **WHEN** security mode is `none` and a caller with no claims exports everything
- **THEN** the response is `200`

#### Scenario: An enrichment of a gettable source joins the export

- **GIVEN** a caller holding `REGISTRY_READ` and `get` on a source with no sensitive column, and an enrichment of that source with
  a sensitive column, on which the caller holds nothing
- **WHEN** the caller exports everything
- **THEN** the response is `200`, and the bundle carries the enrichment with its sensitive column and that column's `sensitive` flag

### Requirement: Bundle format and version compatibility

The bundle SHALL carry `format: "adas-catalog"`, an integer `format_version` (currently `5`), `exported_at`, `skipped`,
`required_system_tables`, `tables` (each `{ table, schema }` in request shape), `pipelines` (each
`{ pipeline, exported_enabled }`) and, when exported with `include_access`, `access` (see "Access export").

The bundle SHALL carry no provenance of the exporting ADAS beyond `exported_at`. A bundle SHALL import into the ADAS version that
exported it or any newer one, apart from the `access` member of a bundle below version `5`, which version `5` defines below.
`format_version` SHALL be raised whenever the shape of any bundle member changes, including a new enum value.

Version `2` adds the `aggregate` declaration's `sql` member. An export SHALL always write the current version, whether or not any
pipeline it carries uses `sql`, so a bundle never claims a version by its content. An ADAS that reads only version `1` therefore refuses
every bundle a version-`2` ADAS writes with the readable `catalog_bundle_version_unsupported` refusal below, rather than the strict
binding's unknown-field `400` that a bundle carrying `sql` under version `1` would meet. A version-`1` bundle SHALL still import into
a version-`2` ADAS unchanged: it carries no `sql`, and every pipeline in it is in form mode.

Version `3` adds an `enrich` transform's `route` with the `dial_app_route` preset, and a `group` pipeline's
`advanced.input_token_budget`. As with version `2`, every export SHALL write `3` whatever its pipelines use, so an ADAS that reads
only version `2` refuses the bundle with `catalog_bundle_version_unsupported` rather than an unknown-field `400`. A version-`1` or
version-`2` bundle SHALL still import into a version-`3` ADAS unchanged: neither carries those members.

Version `4` adds the top-level `access` member. As with the earlier versions, every export SHALL write `4` whether or not it carries
`access`, so an ADAS that reads only version `3` refuses the bundle with `catalog_bundle_version_unsupported` rather than an
unknown-field `400`. A version-`1`, `2` or `3` bundle SHALL still import into a version-`4` ADAS unchanged: none carries `access`.

Version `5` changes the shape of an access entry (see "Access export"): its `columns` also takes a read-column selector,
`{ "selector": "all" }` or `{ "selector": "non_sensitive" }`, an entry whose `privileges` include `read` always carries `columns`,
and `sensitive` is not a privilege key. As with the earlier versions, every export SHALL write `5` whether or not it carries
`access`, so an ADAS that reads only version `4` refuses the bundle with `catalog_bundle_version_unsupported` rather than a `400` on
a `columns` it cannot bind. A version-`1` to `4` bundle SHALL still import its tables and pipelines into a version-`5` ADAS
unchanged.

The `access` member of a bundle below version `5` SHALL NOT be converted. The importing ADAS cannot see the exporting one's column
classification or role mappings, so it cannot tell which of an earlier entry's reads were cleared for sensitive columns, and an
earlier entry granting `read` may carry no `columns`, which a version-`5` entry granting `read` must. Stage 2 SHALL therefore leave
that member unbound, so no binding refusal of "Access import" applies to it. Called without `include_access`, both import calls
SHALL ignore it, as they ignore every `access` member then. Called with `include_access=true`, both SHALL answer `422` with `error`
`validation_error`, whose message names the bundle's version and says the access must be re-exported from an ADAS that supports
version `5`, and SHALL plan and write nothing, tables and pipelines included. This refusal is part of parsing, so it comes before the
`TABLE_GRANT` check of "Access import". A top-level `"access": null` counts as no `access` member here too (see "Access import").

Import SHALL parse in two stages. Stage 1 SHALL read only `format` and `format_version`, leniently: a wrong or missing `format` SHALL
be `400`, and a `format_version` above the highest supported SHALL be `422` with `error` `catalog_bundle_version_unsupported`, whose
message names the bundle's version. Stage 2 SHALL bind the whole bundle strictly: unreadable JSON, an unknown field at any depth,
an unknown enum value, or a constraint violation SHALL be `400`.

One member is exempt, so that a bundle an earlier ADAS wrote still imports: that export also wrote `"empty": false` into every
table's `schema.ttl`, a member no request shape has. Stage 2 SHALL drop exactly that member, a boolean `false` named `empty` in a
table's `schema.ttl`, before it binds. Any other value of it, and an `empty` anywhere else, SHALL stay an unknown field and be `400`.

#### Scenario: Bundle from a newer ADAS

- **WHEN** a bundle with `format_version: 6` that also carries unknown fields is uploaded to an ADAS that supports version 5
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported`, and the message names version 6

#### Scenario: A bundle carrying sql is refused readably by an older ADAS

- **WHEN** a `format_version: 2` bundle holding an aggregate pipeline with `sql` is uploaded to an ADAS that supports only version 1
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported` naming version 2, not a `400` naming `sql`

#### Scenario: A bundle carrying an input token budget is refused readably by an older ADAS

- **WHEN** a `format_version: 3` bundle holding a group pipeline with `advanced.input_token_budget` is uploaded to an ADAS that
  supports only version 2
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported` naming version 3, not a `400` naming
  `input_token_budget`

#### Scenario: A bundle carrying access is refused readably by an older ADAS

- **WHEN** a `format_version: 4` bundle holding an `access` member is uploaded to an ADAS that supports only version 3
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported` naming version 4, not a `400` naming `access`

#### Scenario: A bundle carrying a read-column selector is refused readably by an older ADAS

- **WHEN** a `format_version: 5` bundle whose access entry carries `columns` `{ "selector": "non_sensitive" }` is uploaded to an
  ADAS that supports only version 4
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported` naming version 5, not a `400` naming `columns`

#### Scenario: A version 1 bundle still imports

- **WHEN** a `format_version: 1` bundle exported before the bump is uploaded to an ADAS that supports version 5
- **THEN** it is parsed and planned as before, and each of its aggregate pipelines is imported in form mode

#### Scenario: An earlier version's access is not imported

- **GIVEN** a `format_version: 4` bundle holding table `t` and an `access` member whose entry for `analytics-viewers` on `t` carries
  `privileges` `["read", "sensitive"]` and `columns` `null`
- **WHEN** it is uploaded to `/import/preview` or to `/import` with `include_access=true`
- **THEN** the response is `422` with `error` `validation_error`, its message names version 4 and says the access must be
  re-exported, and nothing is written
- **AND WHEN** a caller that holds `TABLE_CREATE` but not `TABLE_GRANT` uploads it the same way
- **THEN** the response is the same `422` `validation_error`, not `403`, because the refusal comes before the `TABLE_GRANT` check
- **AND WHEN** it is imported without `include_access`
- **THEN** `t` is imported as from a bundle without access, no access entry is written, and the response's `access` list is empty

#### Scenario: Unknown nested field

- **WHEN** a `format_version: 3` bundle carries an unknown field inside a pipeline's transform
- **THEN** the response is `400`

#### Scenario: Unknown field in an access entry

- **WHEN** a `format_version: 5` bundle carries an access entry with a member other than `privileges`, `rows` and `columns`
- **THEN** the response is `400`
- **AND WHEN** that member is `sensitive_columns`
- **THEN** the response is still `400`

#### Scenario: A TTL's leaked empty flag is dropped

- **WHEN** a bundle whose table carries `schema.ttl` `{ "column": "at", "interval": 30, "unit": "day", "empty": false }` is
  previewed
- **THEN** it is parsed as though `empty` were absent, and the table's `ttl` is `30 day`

#### Scenario: Any other empty member in a TTL is refused

- **WHEN** a bundle table's `schema.ttl` carries `"empty": true`
- **THEN** the response is `400` naming `empty` as an unrecognized field

#### Scenario: Missing required nested field

- **WHEN** a `format_version: 3` bundle has a table entry whose `table.name` is blank
- **THEN** the response is `400`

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
- all of a table's column changes SHALL be one schema patch, so their ClickHouse commands are one `ALTER`.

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
`write`; `ordering_key`, `partition_by`, `grain_key`, `source_table`, `identity_column` or `version_column`; and a
pipeline's `kind` or `target`. An object with a change SHALL also be `FAIL` when the caller may not get the table, because the
schema patch resolves a table's columns only for a caller that may get it. For such a caller it resolves every column, whatever
read-column policy applies to the caller's own reads (see [table-management](../table-management/spec.md)), so neither a
sensitive column nor a column policy SHALL make an update `FAIL`, and the drop that reverts an added column on rollback can always
name it. A
pipeline update SHALL be `FAIL` when the bundle's declaration names no member beside `name`, `kind` and `target` (a patch could not
clear the stored one), and when the target's declaration is an incomplete draft, which a rollback could not restore; the draft is
deleted and the bundle imported again instead. The update's privileges ("Import authorization") are checked before any of these
refusals, a refused object counting as one the import set out to update, so a caller lacking them is answered `403`.

What an entry reports of an existing object SHALL be the caller's view of it: for a table the caller may not get, or a pipeline it
may not read (`REGISTRY_READ`), `changes`, `not_applied` and `effects` SHALL be empty and a refusal SHALL only say there is one; for
a table the caller may get, the view is its complete management definition, sensitive columns and columns a column policy hides
from the caller's reads included.

Each object entry SHALL carry `changes[]`, `not_applied[]` and `effects[]`:

- `changes`: `{ op, name, fields }`, `op` one of `update_table`, `add_column`, `update_column`, `disable` and `redeclare`, `name`
  the column for a column change, and `fields` the members that change;
- `not_applied`: `{ kind, name, reason }`, `kind` one of `extra_column`, `column_order`, `sensitive_loosening` and `target_owned`;
- `effects`: `{ kind, pipeline }`, consequences the import reports and does not act on. `kind` is one of `generation_bump`,
  `rebuild_from_zero`, `rearm_required` and `existing_rows_not_rederived`, and `pipeline` names the pipeline affected:
  - a re-declaration bumps that pipeline's `generation` (`generation_bump`);
  - so does a change to an enrichment's columns or column descriptions, which bumps the generation of the pipeline targeting it
    when that is an `enrich` pipeline with an `llm` transform; a Class-1 (`sql`) pipeline re-resolves on each materialize and is
    not bumped, and a disabled draft whose output mapping does not derive keeps its generation;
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

- **GIVEN** a caller holding `TABLE_CREATE` and `modify` on a target table `t` that has a sensitive column, the caller's only
  governing role's `columns` on `t` being `{ "selector": "non_sensitive" }`
- **WHEN** the caller imports, with `OVERWRITE`, a bundle that changes `t`'s description
- **THEN** the `t` entry is `UPDATE`, and `t` carries the bundle's description afterwards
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
- **THEN** the `t` entry is `UPDATE` with an `add_column` change for `x`, and no problem names the column policy
- **AND WHEN** the bundle only rewords a column description of `t`
- **THEN** the `t` entry is `UPDATE`

#### Scenario: A table the caller may not get is reported without its differences

- **GIVEN** a caller holding `TABLE_CREATE` and no grant on table `t`, which has a sensitive column `s` of type `string`
- **WHEN** the caller previews with `SKIP_IF_EXISTS` a bundle retyping `s` and adding a column to `t`
- **THEN** the `t` entry has no `prev`, empty `changes` and `not_applied`, and the response names no stored type
- **AND WHEN** the caller previews the same bundle with `OVERWRITE`
- **THEN** the response is `403` with `error` `forbidden`, naming `TABLE_MODIFY`

### Requirement: Import entries

`ImportPreview` and `ImportResult` SHALL group entries by type (`required_system_tables`, `tables`, `pipelines`, and `access`, whose entries
"Access import entries" defines), each object entry being
`{ name, import_action, prev, next, differs, metadata_only, changes[], not_applied[], effects[], problems[] }`. The rules below are
about object entries; an access entry is not an object.

- `import_action` SHALL be `CREATE` (new), `UPDATE` (exists, and is changed under `OVERWRITE` as "Updating an existing object"
  defines), `SKIP` (exists under `SKIP_IF_EXISTS`, exists with nothing to change under `OVERWRITE`, or a required system table the
  target has) or `FAIL` (exists under `FAIL_IF_EXISTS`, or fails validation under any policy, including a required system table the
  target lacks, a pipeline whose target is held by a differently named pipeline, and a difference `OVERWRITE` cannot apply).
- `prev` SHALL be the target's existing object re-exported in bundle shape, or null when new; `next` SHALL be the bundle's object,
  kept on `SKIP` and `UPDATE` entries too. `prev` SHALL follow the export's visibility rules for the caller: a table the caller may
  get is re-exported with its complete management definition, sensitive columns and columns a column policy hides from the
  caller's reads included (see "Export authorization"), and `prev` is null for a table the caller may not get or a pipeline
  without `REGISTRY_READ`. `differs` is still computed from the full objects.
- An existing user table that is PENDING or FAILED SHALL be `FAIL` under every policy, telling the operator to delete it first; a
  bundle table whose name is a system table on the target SHALL be `FAIL`. An object that depends on a refused object (an enrichment
  of a refused source, a pipeline reading or targeting one) SHALL be `FAIL` naming that dependency.
- An enrichment table to be created, or a pipeline to be created, that depends on a table the bundle neither carries under `tables`
  nor lists under `required_system_tables` SHALL be `FAIL` naming that table when the target does not have it either, a name an SQL
  statement's `FROM` reads excepted as "An SQL declaration's import dependencies are read from its statement" defines. A dependency
  the bundle does not list SHALL also be ACTIVE on the target: one that is PENDING or FAILED there SHALL make the object `FAIL`
  naming it and its state, since nothing over it could be armed, and a table a pipeline reads cannot be deleted for repair while
  that pipeline exists. Its columns are left to the validation pass, and a system table among them is not checked as a required
  system table.
- `differs` SHALL compare the serialized `prev` and `next`, excluding `enabled`, state and timestamps; `metadata_only` SHALL be true
  when only descriptions, display names or tags differ. A `SKIP` entry under `OVERWRITE` MAY therefore carry `differs: true`, its
  differences all listed under `not_applied`.
- `changes`, `not_applied` and `effects` SHALL be filled as "Updating an existing object" defines, and SHALL be empty otherwise.
- Pipeline entries SHALL also carry `armable`, `arm_problems[]` and `reused_name`.
- `ImportResult` entries SHALL add `status`: `created`, `updated`, `skipped`, `rolled_back`, `rollback_failed` or `failed`. An object not
  attempted because the import stopped earlier SHALL be `skipped` with a problem naming where it stopped.
- `import_action` SHALL be written in upper case, as deployment manager writes it.

The top level SHALL carry `env_specific[]` and, on `ImportPreview`, `validation_errors[]` (bundle-level problems: limits, a name
listed twice, a name listed both as a table and as a required system table, and the bundle-level access problems of "Access import"). `ImportResult` SHALL also carry `import_id` and `outcome`:
`completed`; `rolled_back` when an object or the access step failed and compensation removed everything it had created and
reverted everything it had updated; or `rollback_failed` when any entry ended `rollback_failed`.

#### Scenario: Differing object under either policy in preview

- **WHEN** `/import/preview` runs with a bundle whose table `t` differs from the target's `t`, under each policy
- **THEN** every response is `200`, and the `t` entry carries `prev`, `next` and `differs: true`

#### Scenario: Description-only difference

- **WHEN** the only difference between `prev` and `next` is a column description
- **THEN** the entry has `differs: true` and `metadata_only: true`

#### Scenario: A hidden column is omitted from prev

- **GIVEN** a target table `t` with columns `a` and `c`, `c` being sensitive, and a caller holding `TABLE_CREATE` and `get` on `t`
  whose only governing role's `columns` on `t` is `["a"]`
- **WHEN** the caller runs `/import/preview` with a bundle carrying `t`
- **THEN** the `t` entry's `prev` lists both `a` and `c`, `c` with `sensitive: true`

#### Scenario: A dependency in neither the bundle nor the target

- **WHEN** `/import/preview` runs with `resolution_policy=SKIP_IF_EXISTS` and a bundle holding a form-mode pipeline `p` whose input
  `usage_base` the bundle neither carries nor lists, and whose target the bundle carries, on a target without `usage_base`
- **THEN** the `p` entry is `FAIL` naming `usage_base`, and `/import` is `422` with `error` `catalog_import_invalid`
- **AND WHEN** the target has `usage_base`
- **THEN** the `p` entry is `CREATE`
- **AND WHEN** the target's `usage_base` is PENDING or FAILED
- **THEN** the `p` entry is `FAIL` naming `usage_base` and its state, and `/import` is `422` with `error`
  `catalog_import_invalid`

#### Scenario: A converged object with a kept difference is SKIP

- **WHEN** the only difference between a target table and the bundle's is a column the target has and the bundle lacks, and the
  bundle is imported with `OVERWRITE`
- **THEN** the entry is `SKIP` with `differs: true`, an empty `changes` and one `not_applied` item

### Requirement: Import authorization

Import SHALL require `TABLE_CREATE` at both endpoints, and because the create and update services are called in-process it SHALL
repeat the controller gates programmatically: global `TABLE_MODIFY` when the bundle creates any table, `TABLE_MODIFY` on each table
it updates (held globally or granted on that table), and `REGISTRY_ADMIN` when it creates or updates any pipeline. A sensitivity
declaration SHALL need nothing beyond these gates: a created column declared `sensitive`, a sensitive column an update adds, and
`sensitive: true` set on an existing column need no clearance. An import still never clears a `sensitive` flag (see "Updating an
existing object").

A missing privilege SHALL be `403` with `error` `forbidden`. Compensation SHALL delete only objects this import created, without a
`TABLE_DELETE` check, and SHALL revert only objects this import updated. When security is not enforced, every check in this
requirement SHALL be skipped.

#### Scenario: Missing TABLE_MODIFY

- **WHEN** a caller with `TABLE_CREATE` but not `TABLE_MODIFY` imports a bundle that creates a table
- **THEN** the response is `403` with `error` `forbidden`, and nothing is written

#### Scenario: Missing TABLE_MODIFY on an updated table

- **WHEN** a caller with `TABLE_CREATE`, and `TABLE_MODIFY` neither globally nor on table `t`, imports with `OVERWRITE` a bundle
  that updates `t`
- **THEN** the response is `403` with `error` `forbidden`, and nothing is written
- **AND WHEN** a role the caller carries is granted `modify` on `t`
- **THEN** the import updates `t`

#### Scenario: Tightening sensitivity needs TABLE_SENSITIVE

- **WHEN** a caller holding `TABLE_CREATE` and `modify` on `t`, and nothing else, imports with `OVERWRITE` a bundle that sets
  `sensitive: true` on an existing column of `t`
- **THEN** the import marks the column sensitive
- **AND WHEN** a caller holding `TABLE_CREATE` and global `TABLE_MODIFY` imports a bundle that creates a table with a sensitive
  column
- **THEN** the table is created with that column sensitive

#### Scenario: Updating a pipeline needs REGISTRY_ADMIN

- **WHEN** a caller without `REGISTRY_ADMIN` imports with `OVERWRITE` a bundle that re-declares an existing pipeline
- **THEN** the response is `403` with `error` `forbidden`, and nothing is written

#### Scenario: Security mode none

- **WHEN** security mode is `none` and a caller with no claims imports a valid bundle
- **THEN** the import succeeds

### Requirement: Import order and access

Import SHALL apply objects in dependency order: source tables, then enrichment tables, then `enrich` pipelines, then `aggregate`
pipelines, and then, when called with `include_access=true`, access (see "Access import"). Without `include_access` import SHALL write
no access: every table it creates has no access entry, so until an operator grants access with
`PUT /v1/tables/{name}/access?role=<role>` only callers holding the global privileges can see or read a created source. A created
enrichment has no read-side access of its own: it is readable at once by every caller that may read its source, which may be a table
the target already had and had granted, subject to that source's column policies (see
[table-access-control](../table-access-control/spec.md)).

#### Scenario: Imported table has no grants

- **WHEN** a table that has access entries on the source is imported without `include_access`, whether or not it was exported with it
- **THEN** `GET /v1/tables/{name}/access` on the target returns an empty `roles` object

#### Scenario: An imported enrichment of an existing source follows its grants

- **GIVEN** a target on which `analytics-viewers`' entry on `dial_usage_log` carries `read` with `columns`
  `{ "selector": "non_sensitive" }`
- **WHEN** a bundle creating an enrichment of `dial_usage_log` is imported
- **THEN** a caller carrying only `analytics-viewers` reads the new enrichment's non-sensitive columns at once, and
  `GET /v1/tables/{name}/access` on the enrichment returns an empty `roles` object

### Requirement: Access export

With `include_access` true, the bundle SHALL carry a top-level `access` object: one member per covered table, keyed by table name, each
an object with one member per role key (a raw provider role or `*`), holding that role's entry `{ "privileges": [...], "rows": ..., "columns":
... }` in the shape `GET /v1/tables/{name}/access` returns it: `privileges` de-duplicated in the order `get`, `read`, `write`,
`modify`, `rows` as `{ "filter": <filter node> }` or `null`, and `columns` as a read-column selector (`{ "selector": "all" }` or
`{ "selector": "non_sensitive" }`, never expanded into column names), a sorted list or `null`; `rows` and `columns`
SHALL always be present, as `null` when the role has none, and `columns` is never `null` on an entry whose `privileges` include
`read`. An entry SHALL carry these three members only: the `sensitive_columns` that `GET /v1/tables/{name}/access` returns beside
`generation` describes the exporting ADAS's classification and SHALL NOT travel. Tables and roles SHALL be sorted by name. The
member SHALL be present, possibly `{}`, whenever `include_access` was true, and absent otherwise.

A **candidate** table SHALL be every table under `tables`, every access-only table (see "Selective export"), and every system table
that the selection names, that the closure of the objects the bundle keeps reaches (for example, the input of a selected pipeline
whose dependencies the export carries) or, when exporting everything, that the caller may get. A candidate's **candidate entries**
SHALL be its stored entries, or, for a table whose component lists `roles`, the stored entries of the listed roles only: the other
roles' entries are neither carried, nor left behind, nor followed below.

A column policy names an enrichment's column as `<enrichment>.<column>`, and that enrichment's source is always the entry's table.
Only an explicit list names one: a read-column selector names no column, so it pulls nothing in.
Every enrichment that a candidate entry of a candidate other than an access-only table names this way, once steps 1 to 3 below have
kept that entry, SHALL join the closure with
the reason `column policy of <table>`, and SHALL pull in what it pulls in as any other closure table: its `source_table`, the pipeline
that targets it and, through that pipeline, its inputs. This SHALL apply to system-table candidates too, which are otherwise never
expanded. The edge SHALL NOT make the candidate need the enrichment: when exporting everything skips the enrichment, the candidate and
every other object stay, and only the entry is left behind (step 4). Such an enrichment is gettable whenever its source is, and it
meets every other rule a table the closure reaches meets: under a selection, a PENDING or FAILED one SHALL make the export `422` with
`error` `catalog_export_invalid`. A system enrichment named this way SHALL be listed under `required_system_tables`, as every system table the closure reaches
is, and never exported; it stays listed even when step 4 later leaves the entry behind. An entry that steps 1 to 3 leave behind pulls
nothing in, and so does every entry of an access-only table, whose enrichments are left to the target. Every `<enrichment>.<column>`
an entry of any other carried table names is therefore an enrichment under `tables` or under `required_system_tables`, so an import
of a bundle without access-only tables into a target that has the same system tables and none of the bundle's tables meets no access
entry naming a missing enrichment.

The bundle SHALL carry only what a `PUT /v1/tables/{name}/access?role=` on the exporting ADAS would accept now. Each candidate entry
SHALL be reduced in this order, and every part removed SHALL be **left behind**:

1. an enrichment's entry keeps only `write` and `modify`, leaving behind `get`, `read`, `rows` and `columns`;
2. a `*` entry, and every entry of a system table, leaves behind `write` and `modify`;
3. a non-empty entry that the body rules of a `PUT` (see [table-access-control](../table-access-control/spec.md)) still refuse, such as
   one stored for a role that is now a bundle or privilege name, has what remains of it left behind;
4. an entry whose column policy names `<enrichment>.<column>` for an enrichment listed under the bundle's `skipped` has what remains of
   it left behind. Only exporting everything skips objects, and steps 1 to 3 depend only on the entry and the exporting ADAS's catalog,
   so this is the one step that needs the closure, and it runs once the closure is known;
5. an entry left with no privilege and no policy is omitted.

A **covered** table SHALL be a candidate that has at least one entry after this reduction. The bundle SHALL carry the portable entries
of every covered table and nothing for any other candidate. A system enrichment is never covered, since a `PUT` refuses both its read side and its `write` and `modify`. A
system table SHALL contribute only its access, never its definition, and SHALL be listed under `required_system_tables` whenever it is
covered, named by the selection or reached by the closure. In the export preview, a system table under `required_system_tables` that
is there only because exporting everything covers it SHALL carry the reason `access`.

With `include_access` true, the export preview SHALL also return `access`: one item per candidate that is covered or has something left
behind, sorted by table, each `{ table, roles: [<role>...], left_behind: [ { role, entry, error } ] }`. `roles` lists, sorted, the roles
the bundle carries for the table. `left_behind` holds, sorted by role and then in step order, at most one item per role and step. In
`entry` it gives, in entry shape with `rows` and `columns` always present, the part of that role's stored entry the step removed. In
`error` it gives `dependency_skipped` for step 4, and otherwise the code the `PUT`'s checks of the body give that part, in the `PUT`'s
order and with no generation, equal-entry or conflict check:
for example `enrichment_follows_source` for an enrichment's read side, `table_is_system` for `write` or `modify` on a system table, and
`validation_error` for a `*` entry's `write` or `modify` on another table or for a refused role. Without `include_access` the preview
SHALL carry no `access` member. Only the export preview reports what was left behind: neither the bundle nor the import mentions it.

#### Scenario: Access travels with a table

- **GIVEN** a table `t` on which `analytics-viewers` carries `read` with a row policy and `columns`
  `{ "selector": "non_sensitive" }`, and `finance-owners` carries `read` with `columns` `["a", "b"]`
- **WHEN** a caller holding `REGISTRY_READ`, `get` on `t` and `TABLE_GRANT` exports `t` with `include_access: true`
- **THEN** `access.t` holds both entries exactly as `GET /v1/tables/t/access` returns them, `analytics-viewers`' selector
  unexpanded, `access.t` carries no `sensitive_columns`, and `t` is under `tables` as without access

#### Scenario: Exporting everything covers system tables

- **GIVEN** `dial_usage_log` carries an entry for `analytics-viewers`, and no bundle table or pipeline depends on it
- **WHEN** a caller holding `REGISTRY_READ`, `get` on `dial_usage_log` and `TABLE_GRANT` exports everything with
  `include_access: true`
- **THEN** `required_system_tables` contains `dial_usage_log`, `access.dial_usage_log` holds the entry, `dial_usage_log` is not under
  `tables`, and the export preview gives `dial_usage_log` the reason `access`

#### Scenario: A system table selected for its access alone

- **GIVEN** no entry on `dial_usage_log` names an enrichment's column
- **WHEN** the body selects only `{ "type": "table", "name": "dial_usage_log" }` with `include_access: true`
- **THEN** the response is `200`, `tables` and `pipelines` are empty, `required_system_tables` is `["dial_usage_log"]`, and `access`
  holds `dial_usage_log`'s entries

#### Scenario: A system table the closure reaches carries its access

- **GIVEN** a pipeline `p` that reads `dial_usage_log`, which carries an entry for `analytics-viewers`
- **WHEN** only `p` is exported with `include_access: true`
- **THEN** `required_system_tables` contains `dial_usage_log` and `access.dial_usage_log` holds the entry

#### Scenario: A column policy pulls in its enrichment

- **GIVEN** `analytics-viewers`' entry on `dial_usage_log` carries `columns` `["model", "usage_sentiment.label"]`, where
  `usage_sentiment` is an enrichment of `dial_usage_log` that the `enrich` pipeline `sentiment_enrich` targets
- **WHEN** only `dial_usage_log` is exported with `include_access: true`
- **THEN** `tables` holds `usage_sentiment`, `pipelines` holds `sentiment_enrich`, the export preview gives `usage_sentiment` the
  reason `column policy of dial_usage_log`, and `access.dial_usage_log.analytics-viewers` carries the `columns` unchanged
- **AND WHEN** `usage_sentiment` is FAILED
- **THEN** the response is `422` with `error` `catalog_export_invalid` naming `usage_sentiment`

#### Scenario: A read-column selector pulls nothing in

- **GIVEN** `analytics-viewers`' entry on `dial_usage_log` carries `read` with `columns` `{ "selector": "all" }`, and
  `usage_sentiment` is an enrichment of `dial_usage_log` that the `enrich` pipeline `sentiment_enrich` targets
- **WHEN** only `dial_usage_log` is exported with `include_access: true`
- **THEN** `access.dial_usage_log.analytics-viewers` carries `columns` `{ "selector": "all" }`, and `tables` and `pipelines` are
  empty

#### Scenario: A fresh export imports cleanly

- **GIVEN** the bundle of "A column policy pulls in its enrichment"
- **WHEN** it is imported with `include_access=true` into a target that has `dial_usage_log` and no `usage_sentiment`
- **THEN** `outcome` is `completed`, `usage_sentiment` is created before the access is written, and
  `GET /v1/tables/dial_usage_log/access` on the target returns the `analytics-viewers` entry as the bundle holds it

#### Scenario: A left-behind entry pulls nothing in

- **GIVEN** a table `t` that stores, for the bundle name `READ_ONLY_ANALYTIC`, an entry written by an earlier build whose `columns`
  name `e.label`, `e` being an enrichment of `t`
- **WHEN** only `t` is exported with `include_access: true`
- **THEN** `e` is not exported, and the export preview lists `READ_ONLY_ANALYTIC` under `left_behind`

#### Scenario: An entry naming a skipped enrichment stays behind

- **GIVEN** `analytics-viewers`' entry on `dial_usage_log` carries `columns` `["model", "usage_sentiment.label"]`, and
  `usage_sentiment` is FAILED
- **WHEN** everything is exported with `include_access: true`
- **THEN** `usage_sentiment` is listed under `skipped`, `access.dial_usage_log` carries no `analytics-viewers` entry, and the export
  preview lists `analytics-viewers` under `left_behind` with `error` `dependency_skipped`

#### Scenario: A skipped enrichment does not drop the table naming it

- **GIVEN** a user table `t` whose entry for `analytics-viewers` carries `columns` `["a", "e.label"]`, `e` being a FAILED enrichment
  of `t`
- **WHEN** everything is exported with `include_access: true`
- **THEN** `t` is under `tables`, `e` is listed under `skipped` with `reason` `failed`, `access.t` carries no `analytics-viewers`
  entry, and the export preview lists `analytics-viewers` under `left_behind` with `error` `dependency_skipped`

#### Scenario: A column policy naming a system enrichment

- **GIVEN** `analytics-viewers`' entry on `dial_usage_log` names a column of `dial_usage_log_payload`
- **WHEN** only `dial_usage_log` is exported with `include_access: true`
- **THEN** `required_system_tables` is `["dial_usage_log", "dial_usage_log_payload"]`, the export preview gives
  `dial_usage_log_payload` the reason `column policy of dial_usage_log`, `tables` is empty, and `access.dial_usage_log` carries the
  entry

#### Scenario: A selected system enrichment carries no access

- **WHEN** the body selects only `{ "type": "table", "name": "dial_usage_log_payload" }` with `include_access: true`
- **THEN** `required_system_tables` is `["dial_usage_log_payload"]`, `dial_usage_log` is neither required nor covered, and `access` is
  `{}`

#### Scenario: Leftover state stays behind

- **GIVEN** an enrichment `e` that stores, for role `X`, `write` together with a leftover `read` and row policy written by an earlier
  build
- **WHEN** `e` is exported with `include_access: true`
- **THEN** `access.e.X` is `{ "privileges": ["write"], "rows": null, "columns": null }`, and the export preview lists, for `e`, a
  `left_behind` item for `X` whose `entry` carries `read` and the row policy and whose `error` is `enrichment_follows_source`

#### Scenario: A write for everyone stays behind

- **GIVEN** a user table `t` whose `*` entry stores `read` and `write`, written by an earlier build
- **WHEN** `t` is exported with `include_access: true`
- **THEN** `access.t."*"` carries only `read`, and the export preview lists `*` under `left_behind` with `write` and `error`
  `validation_error`

#### Scenario: A system table's write stays behind

- **GIVEN** `dial_usage_log` stores, for role `X`, `read` together with a `write` written by an earlier build
- **WHEN** everything is exported with `include_access: true`
- **THEN** `access.dial_usage_log.X` carries only `read`, and the export preview lists `X` under `left_behind` with `write` and
  `error` `table_is_system`

#### Scenario: Security mode none exports access

- **WHEN** security mode is `none` and a caller with no claims exports everything with `include_access: true`
- **THEN** the response is `200` and the bundle carries `access`

#### Scenario: A role a PUT refuses stays behind whole

- **GIVEN** a table `t` that stores an entry for `READ_ONLY_ANALYTIC`, a bundle name, written by an earlier build, and one for
  `analytics-viewers`
- **WHEN** `t` is exported with `include_access: true`
- **THEN** `access.t` holds only `analytics-viewers`, and the export preview lists `READ_ONLY_ANALYTIC` under `left_behind` with its
  whole entry and `error` `validation_error`

#### Scenario: An export with nothing to carry still says so

- **WHEN** an export with `include_access: true` covers no table
- **THEN** the bundle carries `access: {}`

### Requirement: Access import

Both import calls SHALL accept the optional boolean query parameter `include_access`, defaulting to `false`. Whatever its value, the
`access` member of a bundle of version `5` or above SHALL be bound strictly in stage 2: a `null` table or role value under it SHALL
be `400`, like any constraint
violation, and an entry SHALL bind as a `PUT` body without `generation`, so `rows` takes `filter` or `where`. The `access` member of
a bundle below version `5` is not bound, and is ignored or refused as "Bundle format and version compatibility" defines. A top-level
`"access": null` SHALL count as no `access` member. When the flag is false,
the bound `access` member SHALL be ignored: no access entry is written on any table and the response's `access` list is empty. When it
is true:

- **Names.** Role keys SHALL be trimmed as a `PUT` trims its role, and table keys SHALL match a bundle table name or a target table
  name exactly.
- **Tables named only by access.** An `access` key MAY name a table that is neither under `tables` nor under
  `required_system_tables` when that table exists on the target as a user table, as a bundle exported with `access_only` on a user table does (see
  "Selective export"). Such a table has no object entry of its own: its access entries are planned, checked, applied and reported as
  any other's, and the rule that refuses an entry with its table's refused object entry does not apply to them. A validation pass
  or an apply that stops early still affects them as it affects every access entry.
- **Bundle-level problems.** A bundle with no `access` member, an `access` key naming a table that is neither under `tables` nor under
  `required_system_tables` and is not a user table on the target (it does not exist there, or is a system table there), a role key that is blank once trimmed, and two role keys of one table
  that trim to the same role SHALL
  each be reported under `validation_errors`, and `/import` SHALL answer `422` with `error` `catalog_import_invalid`. Every access
  entry under such a problem SHALL be `FAIL` with a problem naming it, so none of them is checked or applied.
- **Upsert.** Each role entry SHALL replace that role's entry on the target table; every role the bundle does not name on that table
  SHALL keep its entry unchanged. Role names SHALL be copied as they are, with no mapping. The upsert SHALL apply to tables this import
  creates, to existing user tables kept under `SKIP_IF_EXISTS`, to required system tables and to tables named only by access alike.
  An import SHALL never remove an
  entry: a bundle entry with no privilege and no policy SHALL be `FAIL` with `validation_error`, naming
  `DELETE /v1/tables/{name}/access?role=` as the way to remove one.
- **Read-column policies.** An entry's `columns` SHALL be stored as the bundle gives it. A read-column selector SHALL be stored as
  that selector, never expanded into the exporting ADAS's or the target's column names, so `non_sensitive` follows the
  classification of the target's columns as it stands at each read. An explicit list SHALL be stored as listed, sensitive target
  columns included, with no clearance and whatever the importing caller may read itself. Either replaces, on that table, only the
  named role's mapped read-column default (see [table-access-control](../table-access-control/spec.md), "Per-role column
  policies"); no other role's policy changes. An entry granting `read` without `columns`, an unknown selector, an empty list and an
  entry naming the retired `sensitive` privilege key are refused as a `PUT` refuses them, under "Validation" below.
- **Validation.** The shared validation pass SHALL check each entry with the rules a `PUT /v1/tables/{name}/access?role=` applies to its
  body, in the `PUT`'s order (see [table-access-control](../table-access-control/spec.md)), against the target table as it stands once
  the import's tables exist, and without a client `generation`. An entry a `PUT` would refuse SHALL be `FAIL` with a problem that starts with
  the `PUT`'s `error` code (`<code>: <message>`). An entry on a table whose own entry is refused, at planning or in the validation pass, SHALL be `FAIL`
  naming it, except that a `FAIL_IF_EXISTS` conflict does not refuse it, as for every other dependent. When the pass stops before an entry is checked, that entry SHALL be `FAIL`
  with a problem saying it was not checked. The pass SHALL check every entry before it applies any, and SHALL apply only `CREATE` and
  `REPLACE` entries, so it locks no table whose entries all equal the target's. When applying the
  access inside the pass still fails, for example on a lock timeout, every access entry SHALL be `FAIL` with a problem naming the
  failure, and every pipeline SHALL carry the `not checked` arm problem instead of being armed, since the access may be partly
  applied. Any `FAIL` SHALL make `/import` answer `422` with `error` `catalog_import_invalid`.
- **Equality.** An entry SHALL count as equal to the target's when the entry a `PUT` of it would store equals the stored one, so the
  order of `privileges` and of an explicit `columns` list does not matter, and a read-column selector equals the same selector
  only, never the list of columns it selects.
- **Apply.** `/import` SHALL write every access entry in one transaction, after every table and pipeline is created. A failure there SHALL run the compensation of "Best-effort compensation", so either every access entry is
  written or none is, and the access of existing tables is then as it was. `/import` SHALL then answer `200` with that `ImportResult`,
  as when an object fails during apply.
- **Generation and audit.** Each entry written SHALL move the table's access `generation` on by one and set the role's last-change mark,
  as a `PUT` does, and an equal entry SHALL write nothing and move neither. The access step SHALL be audited as at most one revision, none when no entry
  changes, tagged with the import's `import_id`, so the activity feed records one `Update` per changed table, however many of its roles changed, each carrying that
  `importId`.
- **Authorization.** Both calls SHALL require global `TABLE_GRANT`, checked once the bundle is parsed and before the target's access
  is read, so before the programmatic gates of "Import authorization" and the collision check. A caller without it SHALL receive `403` with `error` `forbidden`, and nothing SHALL be written.
  `TABLE_CREATE` at the endpoint SHALL still be required, even for a bundle that carries only access. When security is not enforced,
  this check SHALL be skipped.

#### Scenario: Access lands on a created table

- **GIVEN** a bundle holding table `t` and an entry for `analytics-viewers` on it
- **WHEN** it is imported into a target without `t`, with `include_access=true`
- **THEN** `t` is created and `GET /v1/tables/t/access` on the target returns the `analytics-viewers` entry as the bundle holds it

#### Scenario: Roles the bundle does not name are kept

- **GIVEN** a target whose `dial_usage_log` carries entries for `ops-readers` and `analytics-viewers`, and a bundle whose
  `access.dial_usage_log` holds only `analytics-viewers` with a different entry
- **WHEN** the bundle is imported with `include_access=true`
- **THEN** `analytics-viewers`' entry is the bundle's, and `ops-readers`' entry is unchanged

#### Scenario: An empty entry does not remove a role

- **GIVEN** a target whose `t` carries an entry for `analytics-viewers`, and a bundle holding `t` under `tables` whose
  `access.t.analytics-viewers` is `{ "privileges": [] }`
- **WHEN** it is imported with `resolution_policy=SKIP_IF_EXISTS` and `include_access=true`
- **THEN** that access entry is `FAIL` with `validation_error`, the response is `422` with `error` `catalog_import_invalid`, and
  `analytics-viewers`' entry on the target is unchanged

#### Scenario: Two keys naming one role

- **WHEN** a bundle whose `access.t` has the keys `"analytics-viewers"` and `" analytics-viewers"` is imported with
  `include_access=true`
- **THEN** `/import/preview` reports it under `validation_errors`, and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: A blank role key

- **WHEN** a bundle whose `access.t` has the key `" "` is imported with `include_access=true`
- **THEN** `/import/preview` reports it under `validation_errors`, and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: Access for a table the bundle does not carry

- **WHEN** a bundle whose `access` has a key `u` that is neither under `tables` nor under `required_system_tables` is imported with
  `include_access=true` into a target that has no table `u`
- **THEN** `/import/preview` reports it under `validation_errors`, every access entry on `u` is `FAIL` naming it, and `/import` is
  `422` with `error` `catalog_import_invalid`

#### Scenario: Access for a table only the target has

- **GIVEN** a target whose user table `u` carries entries for `finance-owners` and `analytics-viewers`, and a bundle that carries no
  table or pipeline and whose `access.u` holds a different entry for `analytics-viewers`
- **WHEN** it is imported with `resolution_policy=FAIL_IF_EXISTS` and `include_access=true`
- **THEN** the response is `200` with `outcome` `completed`, the `u`/`analytics-viewers` access entry has `import_action` `REPLACE`
  and `status` `replaced`, `finance-owners`' entry is unchanged, `u`'s definition is unchanged, `u`'s access `generation` has moved
  on by one, and exactly one `Update` of `u` records the change, carrying the import's `importId`
- **AND WHEN** the bundle's entry names a column `u` lacks
- **THEN** that access entry is `FAIL` with a problem naming the column, and `/import` is `422` with `error` `catalog_import_invalid`
- **AND WHEN** the bundle also carries a pipeline `p` that is `FAIL` at planning, its input being in neither the bundle nor the
  target, and the entry for `u` is valid
- **THEN** `/import/preview` still reports the `u`/`analytics-viewers` access entry as `REPLACE`, and `/import` is `422` with `error`
  `catalog_import_invalid`
- **AND WHEN** the target's `u` is a system table instead
- **THEN** `/import/preview` reports it under `validation_errors`, every access entry on `u` is `FAIL`, and `/import` is `422`
  with `error` `catalog_import_invalid`

#### Scenario: A null access value is refused at binding

- **WHEN** a bundle whose `access.t` is `null`, or whose `access.t.analytics-viewers` is `null`, is uploaded to either import call,
  with or without `include_access`
- **THEN** the response is `400`

#### Scenario: An access-only bundle still needs TABLE_CREATE

- **WHEN** a caller holding `TABLE_GRANT` but not `TABLE_CREATE` imports, with `include_access=true`, a bundle that carries only access
  for `dial_usage_log`
- **THEN** the response is `403` with `error` `forbidden`, and nothing is written

#### Scenario: Access lands on a skipped existing table

- **GIVEN** a target that already holds the bundle's table `t` with no entries
- **WHEN** the bundle is imported with `resolution_policy=SKIP_IF_EXISTS` and `include_access=true`
- **THEN** the `t` table entry is `SKIP`, its definition is unchanged, and its access holds the bundle's entries

#### Scenario: Re-running the import writes no access

- **WHEN** a bundle already imported with `resolution_policy=SKIP_IF_EXISTS` and `include_access=true` is imported again the same way
- **THEN** every access entry is `SKIP`, and every covered table's access `generation` is unchanged

#### Scenario: Access revisions carry the import id

- **WHEN** an import with `include_access=true` that replaces an entry on the existing `dial_usage_log` completes with `import_id` `X`
- **THEN** exactly one `Update` of `dial_usage_log` records that change, and it carries `importId` `X`

#### Scenario: Access ignored without the flag

- **WHEN** a bundle carrying `access` is imported without `include_access`
- **THEN** no access entry is written on any table, and the response's `access` list is empty

#### Scenario: The flag on a bundle without access

- **WHEN** a bundle exported without `include_access` is imported with `include_access=true`
- **THEN** `/import/preview` reports it under `validation_errors`, and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: A null access member counts as absent

- **WHEN** a bundle whose top level carries `"access": null` is imported with `include_access=true`
- **THEN** the response is `422` with `error` `catalog_import_invalid` and a validation error saying the bundle has no `access` member,
  not `400`
- **AND WHEN** it is imported without `include_access`
- **THEN** it imports as a bundle without access

#### Scenario: An entry the target table cannot take

- **GIVEN** a bundle whose entry for `analytics-viewers` on `t` carries `columns` `["a", "z"]`, and a target `t` that has no column `z`
- **WHEN** it is imported with `resolution_policy=SKIP_IF_EXISTS` and `include_access=true`
- **THEN** that access entry is `FAIL` with a problem naming `z`, the response is `422` with `error` `catalog_import_invalid`, and
  nothing is written

#### Scenario: A column policy naming an enrichment the target lacks

- **GIVEN** a bundle whose entry for `analytics-viewers` on `dial_usage_log` carries `columns` `["model", "usage_sentiment.label"]`,
  holding no `usage_sentiment` (as an export selecting `dial_usage_log` with `access_only` writes it), and a target without
  `usage_sentiment`
- **WHEN** it is imported with `include_access=true`
- **THEN** that access entry is `FAIL` with a problem naming `usage_sentiment.label`, and `/import` is `422` with `error`
  `catalog_import_invalid`

#### Scenario: Access on a refused table fails with it

- **WHEN** a bundle table `t` is refused by the validation pass, and the bundle carries access for `t`, under `include_access=true`
- **THEN** every access entry on `t` is `FAIL` naming `t`, and no access entry is applied in the pass

#### Scenario: A conflicting table's access is not refused in preview

- **WHEN** `/import/preview` runs with `resolution_policy=FAIL_IF_EXISTS` and `include_access=true` on a bundle holding a table `t` that
  exists on the target, with access for `t`
- **THEN** the `t` table entry is `FAIL` as a conflict, and the access entries on `t` are `CREATE`, `REPLACE` or `SKIP`, not `FAIL`

#### Scenario: Access on a missing system table fails

- **WHEN** a bundle carrying access for a required system table the target does not have is previewed with `include_access=true`
- **THEN** that table's entry is `FAIL`, and every access entry on it is `FAIL` naming it

#### Scenario: Equality ignores order

- **GIVEN** a target `t` on which `analytics-viewers` stores `privileges` `["get", "read"]` and `columns` `["a", "b"]`
- **WHEN** a bundle whose entry for it carries `["read", "get"]` and `["b", "a"]` is previewed with `include_access=true`
- **THEN** that access entry is `SKIP`

#### Scenario: Importing access needs TABLE_GRANT

- **WHEN** a caller holding every privilege the bundle's objects need, but not `TABLE_GRANT`, imports with `include_access=true`
- **THEN** the response is `403` with `error` `forbidden`, and nothing is written

#### Scenario: The TABLE_GRANT check precedes the collision check

- **WHEN** a caller without `TABLE_GRANT` imports, with `resolution_policy=FAIL_IF_EXISTS` and `include_access=true`, a bundle holding
  a table that already exists on the target
- **THEN** the response is `403` with `error` `forbidden`, not `409`

#### Scenario: The TABLE_GRANT check precedes the object gates

- **WHEN** a caller holding `TABLE_CREATE` but neither `TABLE_GRANT` nor `TABLE_MODIFY` imports, with `include_access=true`, a
  bundle holding a table the target lacks
- **THEN** the response is `403` with `error` `forbidden` and a message naming `TABLE_GRANT`, not `TABLE_MODIFY`

#### Scenario: Access lands whole or not at all

- **GIVEN** a bundle that creates table `t` and carries access for `t` and for `dial_usage_log`
- **WHEN** writing the access fails during `/import` with `include_access=true`
- **THEN** the response is `200`, `t` is removed by compensation, the target's `dial_usage_log` access is as it was, and `outcome`
  is `rolled_back`

#### Scenario: The generation moves as a PUT moves it

- **GIVEN** a target `dial_usage_log` at access `generation` `7`
- **WHEN** an import with `include_access=true` replaces one role's entry on it and creates another's
- **THEN** its `generation` is `9`, and a `PUT` of a different entry for either role carrying `generation` `7` is refused `409` with
  `error` `access_conflict`

#### Scenario: Security mode none imports access

- **WHEN** security mode is `none` and a caller with no claims imports a valid bundle with `include_access=true`
- **THEN** the import succeeds and the bundle's access entries are written

#### Scenario: Selectors preserve live intent

- **GIVEN** a bundle holding table `t` whose entry for `analytics-viewers` carries `read` with `columns`
  `{ "selector": "non_sensitive" }`
- **WHEN** it is imported with `include_access=true` into a target without `t`
- **THEN** `GET /v1/tables/t/access` on the target returns `columns` `{ "selector": "non_sensitive" }` for `analytics-viewers`, not
  a list of column names
- **AND WHEN** the same bundle is imported again with `resolution_policy=SKIP_IF_EXISTS` and `include_access=true`
- **THEN** that access entry is `SKIP`

#### Scenario: Explicit overrides replace the target macro

- **GIVEN** a target table `t` whose column `s` is classified sensitive, and a bundle whose entry for `analytics-viewers` on `t`
  carries `read` with `columns` `["a", "s"]`
- **WHEN** a caller holding every privilege the import needs, whose own reads of `t` exclude `s`, imports it with
  `include_access=true`
- **THEN** the access entry is `CREATE` with no problem, and the target stores `["a", "s"]` for `analytics-viewers` on `t`, which
  then governs that role's reads of `t` in place of the `non_sensitive` default its role mapping gives it

#### Scenario: A read entry without columns or with the retired key is refused

- **WHEN** a bundle whose entry for `analytics-viewers` on `t` carries `privileges` `["read"]` and no `columns` is imported with
  `include_access=true`
- **THEN** that access entry is `FAIL` with a problem starting `validation_error`, and `/import` is `422` with `error`
  `catalog_import_invalid`
- **AND WHEN** the entry instead carries `privileges` `["read", "sensitive"]` and `columns` `["a"]`
- **THEN** that access entry is `FAIL` with a problem starting `validation_error` and naming `sensitive`

### Requirement: Selective export

An `ExportRequest` component SHALL accept optional selectors that narrow what it brings into the bundle, so that one pipeline,
or some roles' access entries of one table, can be promoted into an environment that already has the tables they need:

- `dependencies` (boolean, pipeline components only, default `true`). `false` SHALL export the pipeline alone: on its own account the
  export SHALL NOT pull in its inputs, its target or the enrichments it reads, SHALL NOT list any of them under
  `required_system_tables`, and SHALL carry no access for them. The pipeline itself travels as "Pipelines travel in source
  projection" defines, and the import creates it only when each table it depends on is in the bundle or on the target, as "Import
  entries" defines.
- `access_only` (boolean, table components only, default `false`). `true` SHALL carry only that table's access entries: unless
  another component's closure reaches the table (below), the export SHALL NOT write it under `tables`, and SHALL NOT pull in its
  `source_table`, the pipeline that targets it, or any enrichment its column policies name. A selected system table is listed under
  `required_system_tables`, as every system table the selection names is; a user table is named at most as a key of the bundle's
  `access` member, which it is when it is covered.
- `roles` (list of role names, table components only). The table's candidate entries (see "Access export") SHALL be the stored
  entries of the listed roles only, whether or not the component sets `access_only`; without `roles` every stored entry is a
  candidate entry. Each listed role SHALL be trimmed and compared with the table's stored roles as
  `GET /v1/tables/{name}/access?role=` compares them, and roles that trim to the same name count once. A listed role whose stored
  entry the reduction of "Access export" removes entirely is left behind as that requirement defines, and the bundle carries nothing
  for it.

A selector is present when its member is given with a non-null value; an absent or `null` member takes the default. Two selections
of one object are the same when their selectors are equal once defaults are applied, `roles` being compared as a set of trimmed
names, so `{ "type": "table", "name": "t" }` and `{ "type": "table", "name": "t", "access_only": false }` are the same.

A table selected with `access_only: true` that no component's closure reaches is an **access-only table**. When another component's
closure does reach it, the table travels as that closure decides, under `tables` or `required_system_tables` with the closure's
reason, its entries pull in the enrichments their column policies name as "Access export" defines for any table the closure
reaches, system tables included, and its component's `roles` still limits its candidate entries. Likewise a pipeline selected with
`dependencies: false` that another component's closure reaches is expanded as that closure decides, and meets every rule a pipeline
the closure reaches meets; one that no component's closure reaches is an **unexpanded pipeline**.

The refusals, in this order:

- A selector present on a component of the other type (`dependencies` on a table; `access_only` or `roles` on a pipeline), whatever
  its value, an empty `roles` list, a `roles` item that is not a JSON string (a number, `null` or a nested array), and a listed role
  that is blank once trimmed SHALL be `400` `bad_request` when the body is read, before any privilege or selection check.
- `access_only: true`, or `roles`, on a request whose `include_access` is not true SHALL be `422` `catalog_export_invalid`, after the
  endpoint's `REGISTRY_READ` check and before any name is resolved.
- Two components naming the same object with different selections SHALL be `422` `catalog_export_invalid`, checked after the
  `TABLE_GRANT` check of "Export authorization" and before any name is resolved. Components naming one object the same way count
  once.
- A table component's table SHALL be checked for `TABLE_GET` as "Export authorization" defines (`404` `not_found`, naming no role). A
  listed role with no stored entry on that table SHALL then be `404` `not_found`, naming the table and the first such role in the
  order listed. Both are checked
  as each component is resolved, before the closure is walked, so before every refusal of "Excluded and system tables on export" for
  a PENDING, FAILED or OTLP landing table or an unresolvable pipeline, whether the selection names it or a closure reaches it.
- An access-only table none of whose candidate entries survives the reduction of "Access export" (one that stores no entry, or
  whose entries all stay behind) SHALL be `422` `catalog_export_empty`, on `/export` and `/export/preview` alike, since the
  selection would carry nothing for it. It is checked once the closure is resolved, so after the refusals of "Excluded and
  system tables on export".

A selection that walks no closure checks nothing only a closure needs: an access-only table and an unexpanded pipeline SHALL NOT make
a selection `422` on account of a PENDING, FAILED or OTLP landing table, and an unexpanded pipeline SHALL NOT on account of a
declaration that no longer resolves, since the tables it reads are never computed. An unexpanded pipeline needs no `TABLE_GET` on
the tables it reads or targets, because a pipeline read
already exposes its whole declaration to a `REGISTRY_READ` holder (see [pipeline-registry](../pipeline-registry/spec.md)); with
`include_access` the export still needs `TABLE_GRANT`.

The export preview SHALL list a pipeline selected with `dependencies: false` with the reason `selected`, whether or not another
component's closure reaches it. It SHALL NOT list an access-only user table
among its objects; that table appears at most in the preview's `access`, as a candidate. A request that sets no selector SHALL resolve
as the other requirements define, and the bundle's `format_version` SHALL NOT change on account of a selector.

#### Scenario: A pipeline exported alone

- **GIVEN** an `enrich` pipeline `sentiment_enrich` that reads `dial_usage_log` and targets `usage_sentiment`
- **WHEN** the body selects only `{ "type": "pipeline", "name": "sentiment_enrich", "dependencies": false }`
- **THEN** the response is `200`, `pipelines` holds only `sentiment_enrich`, and `tables` and `required_system_tables` are empty
- **AND** the export preview lists `sentiment_enrich` with the reason `selected`

#### Scenario: A pipeline alone carries no access

- **WHEN** the same pipeline is exported with `dependencies: false` and `include_access: true`
- **THEN** `required_system_tables` is empty and `access` is `{}`

#### Scenario: A pipeline-only bundle imports where its tables exist

- **GIVEN** the bundle of "A pipeline exported alone", and a target that has `dial_usage_log` and `usage_sentiment`, has never had a
  pipeline named `sentiment_enrich`, and has no pipeline targeting `usage_sentiment`
- **WHEN** it is imported with `resolution_policy=FAIL_IF_EXISTS`
- **THEN** `sentiment_enrich` has `import_action` `CREATE`, it is created disabled, and `outcome` is `completed`
- **AND WHEN** the target lacks `usage_sentiment`
- **THEN** the `sentiment_enrich` entry is `FAIL` naming `usage_sentiment`, and `/import` is `422` with `error`
  `catalog_import_invalid`

#### Scenario: A pipeline alone is exported whatever its tables' state

- **GIVEN** a pipeline `p` whose target is PENDING
- **WHEN** the body selects only `{ "type": "pipeline", "name": "p", "dependencies": false }`
- **THEN** the response is `200` and `pipelines` holds `p`
- **AND WHEN** `p` instead reads an OTLP landing table, or its declaration no longer resolves
- **THEN** the response is still `200` and `pipelines` holds `p`

#### Scenario: A pipeline another component reaches is expanded

- **GIVEN** a table `t` that the aggregate pipeline `p` targets, `p` reading `usage_base`
- **WHEN** the body selects `{ "type": "table", "name": "t" }` and `{ "type": "pipeline", "name": "p", "dependencies": false }`
- **THEN** `tables` holds `t` and `usage_base`, `pipelines` holds `p`, and the export preview gives `p` the reason `selected`
- **AND WHEN** `usage_base` is PENDING
- **THEN** the response is `422` with `error` `catalog_export_invalid`

#### Scenario: A pipeline alone needs no get on its tables

- **WHEN** a caller holding `REGISTRY_READ`, but no `get` on the target of pipeline `p`, selects
  `{ "type": "pipeline", "name": "p", "dependencies": false }`
- **THEN** the response is `200` and `pipelines` holds `p`

#### Scenario: One role's policy exported alone

- **GIVEN** a user table `t` that carries entries for `analytics-viewers` and `finance-owners`
- **WHEN** the body selects only `{ "type": "table", "name": "t", "access_only": true, "roles": ["analytics-viewers"] }` with
  `include_access: true`
- **THEN** the response is `200`, `tables`, `pipelines` and `required_system_tables` are empty, and `access.t` holds only
  `analytics-viewers`' entry
- **AND** the export preview lists no object, and its `access` lists `t` with `roles` `["analytics-viewers"]` and no `left_behind`
  item for `finance-owners`

#### Scenario: A column policy travels without its enrichment

- **GIVEN** a user table `t` whose entry for `analytics-viewers` carries `columns` `["a", "e.label"]`, `e` being an enrichment of `t`
- **WHEN** `t` is selected with `access_only: true` and `include_access: true`
- **THEN** `access.t.analytics-viewers` carries the `columns` unchanged, and `e` is neither under `tables` nor under
  `required_system_tables`

#### Scenario: An access-only system table pulls nothing in

- **GIVEN** `analytics-viewers`' entry on `dial_usage_log` carries `columns` `["model", "usage_sentiment.label"]`
- **WHEN** `dial_usage_log` is selected with `access_only: true` and `include_access: true`
- **THEN** `required_system_tables` is `["dial_usage_log"]`, `tables` and `pipelines` are empty, and `access.dial_usage_log` carries
  the entry
- **AND** the export preview gives `dial_usage_log` the reason `selected`

#### Scenario: An access-only table is exported whatever its state

- **GIVEN** a PENDING user table `t` that carries an entry for `analytics-viewers`
- **WHEN** `t` is selected with `access_only: true` and `include_access: true`
- **THEN** the response is `200` and `access.t` holds the entry
- **AND WHEN** `t` is instead an OTLP landing table carrying that entry
- **THEN** the response is still `200` and `access.t` holds the entry

#### Scenario: A hidden column does not refuse an access-only export

- **GIVEN** a caller holding `REGISTRY_READ`, `TABLE_GRANT` and `get` on `t`, whose only governing role's `columns` on `t` omits
  column `c`
- **WHEN** the caller selects `t` with `access_only: true` and `include_access: true`
- **THEN** the response is `200`, `access.t` carries `t`'s entries, and `tables` is empty

#### Scenario: Roles limit a table that travels whole

- **GIVEN** a user table `t` that carries entries for `analytics-viewers` and `finance-owners`
- **WHEN** the body selects `{ "type": "table", "name": "t", "roles": ["finance-owners"] }` with `include_access: true`
- **THEN** `tables` holds `t`, and `access.t` holds only `finance-owners`' entry

#### Scenario: An unlisted role's column policy pulls nothing in

- **GIVEN** `dial_usage_log` carries an entry for `analytics-viewers` with no column policy, and one for `finance-owners` whose
  `columns` name `usage_sentiment.label`
- **WHEN** `dial_usage_log` is selected with `roles` `["analytics-viewers"]` and `include_access: true`
- **THEN** `usage_sentiment` is not under `tables`, `access.dial_usage_log` holds only `analytics-viewers`' entry, and the export
  preview has no `left_behind` item for `finance-owners`

#### Scenario: An access-only table another component reaches travels whole

- **GIVEN** a pipeline `p` that targets `t`, and `t` carrying entries for `analytics-viewers` and `finance-owners`
- **WHEN** the body selects `{ "type": "pipeline", "name": "p" }` and
  `{ "type": "table", "name": "t", "access_only": true, "roles": ["analytics-viewers"] }` with `include_access: true`
- **THEN** `tables` holds `t`, `access.t` holds only `analytics-viewers`' entry, and the export preview gives `t` the reason
  `target of p`

#### Scenario: An access-only system table another component reaches follows its column policies

- **GIVEN** a pipeline `p` that reads `dial_usage_log`, and `analytics-viewers`' entry on `dial_usage_log` whose `columns` name
  `usage_sentiment.label`, `usage_sentiment` being an enrichment of `dial_usage_log` that `sentiment_enrich` targets
- **WHEN** the body selects `{ "type": "pipeline", "name": "p" }` and `{ "type": "table", "name": "dial_usage_log", "access_only": true }`
  with `include_access: true`
- **THEN** `required_system_tables` holds `dial_usage_log`, `tables` holds `usage_sentiment`, and `pipelines` holds `p` and
  `sentiment_enrich`

#### Scenario: A malformed selector

- **WHEN** the body selects `{ "type": "pipeline", "name": "p", "roles": ["analytics-viewers"] }`, or
  `{ "type": "table", "name": "t", "dependencies": true }`, or `{ "type": "table", "name": "t", "roles": [] }`, or
  `{ "type": "table", "name": "t", "roles": [" "] }`, or `{ "type": "table", "name": "t", "roles": [1] }`, or
  `{ "type": "table", "name": "t", "roles": [["a"]] }`
- **THEN** the response is `400` with `error` `bad_request`, also for a caller without `REGISTRY_READ`

#### Scenario: Access selectors without include_access

- **WHEN** the body selects `{ "type": "table", "name": "t", "access_only": true }`, or
  `{ "type": "table", "name": "t", "roles": ["analytics-viewers"] }`, and does not set `include_access`
- **THEN** the response is `422` with `error` `catalog_export_invalid`
- **AND WHEN** the body selects `{ "type": "table", "name": "does_not_exist", "access_only": true }` without `include_access`
- **THEN** the response is `422` with `error` `catalog_export_invalid`, not `404`
- **AND WHEN** a caller without `REGISTRY_READ` sends `{ "type": "table", "name": "t", "access_only": true }` without `include_access`
- **THEN** the response is `403` with `error` `forbidden`

#### Scenario: A role with no entry

- **WHEN** `t` is selected with `access_only: true`, `roles` `["does-not-exist"]` and `include_access: true`, and `t` stores no
  entry for `does-not-exist`
- **THEN** the response is `404` with `error` `not_found`, and the message names `t` and `does-not-exist`
- **AND WHEN** `t` is selected without `access_only`, with the same `roles`, and its closure reaches a PENDING table
- **THEN** the response is still `404` with `error` `not_found`, not `422`

#### Scenario: One object selected two ways

- **WHEN** the body selects `{ "type": "table", "name": "t" }` and `{ "type": "table", "name": "t", "access_only": true }` with
  `include_access: true`
- **THEN** the response is `422` with `error` `catalog_export_invalid`
- **AND WHEN** both components name a table that does not exist
- **THEN** the response is still `422` with `error` `catalog_export_invalid`, not `404`
- **AND WHEN** the caller lacks `TABLE_GRANT`
- **THEN** the response is `403` with `error` `forbidden`

#### Scenario: One object selected the same way twice

- **GIVEN** a table `t` that stores entries for `a` and `b`
- **WHEN** the body selects `{ "type": "table", "name": "t" }` and `{ "type": "table", "name": "t", "access_only": false }`, or
  `t` twice with `roles` `["a", "b"]` and `[" b", "a"]`, with `include_access: true`
- **THEN** the response is `200`, as for one selection of `t`

#### Scenario: An access-only table the caller cannot get

- **WHEN** a caller holding `REGISTRY_READ` and `TABLE_GRANT`, but no `get` on `t`, selects `t` with `access_only: true`,
  `roles` `["does-not-exist"]` and `include_access: true`
- **THEN** the response is `404` with `error` `not_found`, and the message does not name `does-not-exist`

#### Scenario: An access-only table with nothing to carry

- **GIVEN** a user table `t` that stores no access entry
- **WHEN** `t` is selected with `access_only: true` and `include_access: true`, to `/export` or to `/export/preview`
- **THEN** the response is `422` with `error` `catalog_export_empty`
- **AND WHEN** `t`'s only stored entry is one for `READ_ONLY_ANALYTIC`, a bundle name an earlier build stored
- **THEN** the response is still `422` with `error` `catalog_export_empty`
