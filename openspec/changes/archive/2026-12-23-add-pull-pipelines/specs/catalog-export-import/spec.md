# Spec Delta

## MODIFIED Requirements

### Requirement: Bundle format and version compatibility

The bundle SHALL carry `format: "adas-catalog"`, an integer `format_version` (currently `5`), `exported_at`, `skipped`,
`required_system_tables`, `tables` (each `{ table, schema }` in request shape), `pipelines` (each
`{ pipeline, exported_enabled }`) and, when exported with `include_access`, `access` (see "Access export").

The bundle SHALL carry no provenance of the exporting ADAS beyond `exported_at`. A bundle SHALL import into the ADAS version that
exported it or any newer one. `format_version` SHALL be raised whenever the shape of any bundle member changes, including a new enum value.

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

Version `5` adds the pipeline kind `pull` with its members `source`, `columns`, `write` and `guards`. As with the earlier versions,
every export SHALL write `5` whatever its pipelines are, so an ADAS that reads only version `4` refuses the bundle with
`catalog_bundle_version_unsupported` rather than an unknown-field `400`. A bundle of version `1` to `4` SHALL still import into a
version-`5` ADAS unchanged: none carries a `pull` pipeline.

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

#### Scenario: A bundle carrying a pull pipeline is refused readably by an older ADAS

- **WHEN** a `format_version: 5` bundle holding a `pull` pipeline is uploaded to an ADAS that supports only version 4
- **THEN** the response is `422` with `error` `catalog_bundle_version_unsupported` naming version 5, not a `400` naming `pull`

#### Scenario: A version 1 bundle still imports

- **WHEN** a `format_version: 1` bundle exported before the bump is uploaded to an ADAS that supports version 5
- **THEN** it is parsed and planned as before, and each of its aggregate pipelines is imported in form mode

#### Scenario: Unknown nested field

- **WHEN** a `format_version: 3` bundle carries an unknown field inside a pipeline's transform
- **THEN** the response is `400`

#### Scenario: Unknown field in an access entry

- **WHEN** a `format_version: 4` bundle carries an access entry with a member other than `privileges`, `rows` and `columns`
- **THEN** the response is `400`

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
`inputs: []`, the patch's spelling of that, so a target declaring that parent as its source converges on it. Its `enabled` state SHALL be kept, except that an enabled `aggregate` or `pull` pipeline SHALL be disabled
first (`disable`), because a declaration patch on an enabled pipeline of either kind is refused, and SHALL stay disabled (see "Pipelines are
imported disabled").

A difference no listed change reaches SHALL make the entry `FAIL`, naming the field and saying the object must be deleted and
re-imported or changed by hand: a column's `source_name`, `type`, `element_type`, `nullable` or enum values; a table's `type` or
`write`; `ordering_key`, `partition_by`, `grain_key`, `source_table`, `identity_column` or `version_column`; and a
pipeline's `kind` or `target`. An object with a change SHALL also be `FAIL` when the target table holds a column hidden from the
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
  - an `aggregate` or `pull` pipeline the import disabled must be re-armed (`rearm_required`);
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

#### Scenario: An enabled pull pipeline is disabled and left disabled

- **GIVEN** an enabled `pull` pipeline `budget-instances-pull`
- **WHEN** a bundle changing its `columns` is imported with `OVERWRITE`
- **THEN** the entry carries the changes `disable` and `redeclare` and the effects `generation_bump` and `rearm_required`, and
  afterwards the pipeline is disabled with the bundle's `columns`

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

### Requirement: Shared validation pass

Both import calls SHALL run one validation pass that executes the real table create, define-schema, table update, schema-patch,
pipeline create and pipeline patch services inside a single Postgres transaction that is always rolled back, with ClickHouse DDL
replaced by a no-op, and then runs the
arm-time pipeline checks on each pipeline it created or updated and left disabled, once every pipeline is created or updated and, when the import is called with
`include_access=true` and no access entry is `FAIL`, every access entry of the bundle is applied in the same transaction (see
"Access import"), to fill `armable` and `arm_problems`. An updated pipeline that stays enabled SHALL be checked by its own
re-declaration, which runs the arm-time gate because it leaves the pipeline enabled, and a refusal there SHALL make its entry `FAIL`.
An enabled pipeline the update disables (an `aggregate` or a `pull` one) SHALL be `FAIL` too when the arm-time checks refuse it as the import
leaves it, since the import would stop a running pipeline that could not be armed again. Every enabled pipeline that reads or writes
a table the import updates, and that the import does not re-declare, in the bundle or not, SHALL be disabled and armed again inside
the pass, so the arm-time gate judges it against the tables as the import leaves them: a refusal SHALL make each updated table it
depends on `FAIL`, naming the pipeline, and a bundle pipeline among them `armable: false`. A pipeline reads or writes a table when
it targets it, declares it as its input, follows it as its target's parent, or reads it as an enrichment through its input's grain
join.

Before writing anything the pass SHALL lock every table it updates, enrichments first and otherwise by name, the order the table
services lock an enrichment and its source in, and SHALL hold the locks until it rolls back. A lock not granted within
`tables.lock-timeout` SHALL answer both calls `409` with `error` `table_busy` (retryable), never a refused bundle.
`armable`, `arm_problems` and each access entry's `ineffective_grants` SHALL
therefore describe the target as the import would leave it, its access included. When an access entry is `FAIL` before the access
is applied (an entry the checks refuse, or a bundle-level problem), none SHALL be applied: arming SHALL still run, against the target
without the bundle's access. When applying the access inside the pass fails, every access entry SHALL be `FAIL` and every pipeline
SHALL carry the `not checked` arm problem instead of being armed, as "Access import" defines. In both cases every access entry's
`ineffective_grants` SHALL be empty. The pass SHALL run in its own transaction, never a caller's, and SHALL tag its log lines with `catalog_import_validation=true`
in the MDC, since the services it calls log registrations, patches and arms that are rolled back. A SQL-level failure while arming SHALL leave
the remaining pipelines with a `not checked` arm problem.

The pass SHALL check identifier rules, reserved names, `max-tables` against the total after import, and `max-columns-per-table`
including injected provenance columns and the columns an update adds. It SHALL list every Java-side refusal; a SQL-level failure SHALL stop the pass at that object
and be reported on it.

#### Scenario: An update leaving an enabled aggregate unarmable is refused

- **GIVEN** an enabled `aggregate` `cx-rollup` writing measures `total` and `events` into `cx_roll`
- **WHEN** a bundle dropping the `events` measure is previewed with `OVERWRITE`, `cx_roll` keeping its `events` column
- **THEN** the pipeline entry is `FAIL`, saying it could not be armed again, `/import` is `422`, and `cx-rollup` stays enabled

#### Scenario: A table update breaking an enabled pipeline outside the bundle is refused

- **GIVEN** an enabled `aggregate` `cx-rollup` that sums `cx_base.score` into the non-sensitive `cx_roll.total`
- **WHEN** a bundle carrying only `cx_base`, with `score` marked sensitive, is previewed with `OVERWRITE`
- **THEN** the `cx_base` entry is `FAIL`, saying the update would break enabled pipeline `cx-rollup`, and `/import` is `422`

#### Scenario: A held table lock is a retryable conflict

- **WHEN** another transaction holds the row lock of a table an `OVERWRITE` preview updates past `tables.lock-timeout`
- **THEN** the preview answers `409` with `error` `table_busy`

#### Scenario: Armable reported on a fresh target

- **WHEN** `/import/preview` runs a bundle of a source table, an enrichment, an aggregate target, an enrich pipeline and an aggregate
  pipeline on an empty target
- **THEN** each pipeline entry reports `armable: true`, and nothing is written

#### Scenario: Missing target column

- **WHEN** a skipped existing target table lacks a column a bundle pipeline requires
- **THEN** that pipeline reports `armable: false` with an `arm_problems` entry naming the column

#### Scenario: A column an update adds satisfies a pipeline

- **WHEN** the same bundle is imported with `OVERWRITE`, and the bundle's version of that table carries the column
- **THEN** the table entry is `UPDATE` with an `add_column` change for it, and the pipeline reports `armable: true`

#### Scenario: Table limit counted on the total

- **WHEN** the target holds `max-tables - 1` tables and the bundle creates two
- **THEN** `validation_errors` reports the limit and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: An update over the column limit is refused

- **WHEN** an `OVERWRITE` update would bring a target table over `max-columns-per-table`
- **THEN** the table entry is `FAIL` naming the limit and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: An enabled enrich re-declaration the gate refuses fails in preview

- **WHEN** an `OVERWRITE` import re-declares an enabled `enrich` pipeline with a declaration the arm-time gate refuses on the target
- **THEN** the pipeline entry is `FAIL` with the gate's problem, and `/import` is `422` with `error` `catalog_import_invalid`

#### Scenario: An imported row policy that confines the importer is reported at arm time

- **GIVEN** a bundle holding a pipeline that reads table `t`, and whose `access` gives a role the importing caller carries a row policy
  on `t` that confines the caller's reads of `t`
- **WHEN** `/import/preview` runs with `include_access=true`
- **THEN** the pipeline entry reports `armable: false` with an `arm_problems` entry saying that a row policy confines the caller's
  reads of `t`, and nothing is written

#### Scenario: Arming runs without the access when an access entry fails

- **GIVEN** the same bundle, with a second access entry the target cannot take
- **WHEN** `/import/preview` runs with `include_access=true`
- **THEN** that entry is `FAIL`, the pipeline entry reports `armable: true` with no `arm_problems` entry about a row policy, and every
  access entry's `ineffective_grants` is empty

### Requirement: Pipelines are imported disabled

Import SHALL create every pipeline disabled, whatever its `exported_enabled`. An `OVERWRITE` update SHALL keep an existing pipeline's
`enabled` state, except an enabled `aggregate` or `pull` pipeline it re-declares, which SHALL be left disabled. Arming SHALL remain a separate
`PATCH enabled=true`, which re-runs the arm-time validation; the import preview SHALL be recommended before arming and SHALL NOT be
enforced. Import SHALL NOT arm a pipeline: the order in which pipelines are armed is the operator's, as the runbook sets out.

#### Scenario: Enabled source pipeline lands disabled

- **WHEN** a pipeline exported with `exported_enabled: true` is imported
- **THEN** `GET /v1/pipelines/{name}` on the target reports `enabled: false`, and `PATCH enabled=true` then succeeds

#### Scenario: An updated enrich pipeline keeps running

- **WHEN** an enabled `enrich` pipeline is re-declared by an `OVERWRITE` import
- **THEN** `GET /v1/pipelines/{name}` reports `enabled: true` afterwards

#### Scenario: A disabled pipeline stays disabled

- **WHEN** a disabled pipeline of any kind is re-declared by an `OVERWRITE` import
- **THEN** it is still disabled afterwards

### Requirement: Environment-specific values reported

The import preview and result SHALL list under `env_specific` every environment-specific value in the bundle, each item being
`{ type, name, field, value, target_value, kept }`. The environment-specific fields are:

- **target-owned:** every `advanced` member (`rows_per_scan`, `rows_per_call`, `rate_rpm`, `sample_fraction`,
  `input_token_budget`), `trigger.cron`, the deployment binding `transform.preset`, `transform.model` and
  `transform.route`, a `pull` pipeline's `source.connection`, `source.as_of.max_age` and `source.confirm_after`, and table `ttl`;
- **bundle-owned, reported only:** absolute date literals in filters and in an `aggregate` pipeline's `sql`.

One rule set SHALL decide both what this list reports and what an `OVERWRITE` update keeps.

An item SHALL be listed for each such field whose bundle value is set and, on an existing object, for each whose target value is set.
`value` is the bundle's value and `target_value` the target's, null on a new object and null when the caller may not read the
target's object (a table it may not get, a pipeline without `REGISTRY_READ`). `kept` SHALL be `true` when the target's value
stays in place of the bundle's: on an existing object, for a target-owned field. The deployment binding is the exception: under
`OVERWRITE`, when the bundle's `transform.preset` differs from the target's, the bundle's whole binding is taken and its three
items are `kept: false`. So is `advanced.input_token_budget` unless both triggers are `group`, the one kind the budget is valid on:
a bundle moving a pipeline to another trigger takes its own budget (none), and the item is `kept: false`. A target-owned `advanced` member the target leaves unset stays unset. A date literal, and every field of a new
object, SHALL be `kept: false`.

Import SHALL NOT validate `transform.model` against the target. A date literal in `sql` SHALL be reported under the field
`sql`, found by the same literal scan as a filter's, so a statement's `WHERE request_time >= '2026-08-05'` is as visible to the operator
as the same predicate written as a filter.

#### Scenario: Model listed

- **WHEN** a bundle pipeline declares `transform.model: gemini-2.5-flash-lite`
- **THEN** `env_specific` holds an entry naming that pipeline, the field `transform.model` and the value

#### Scenario: Date literal in an SQL statement listed

- **WHEN** a bundle aggregate pipeline's `sql` carries `WHERE request_time >= '2026-08-05'`
- **THEN** `env_specific` holds an entry naming that pipeline, the field `sql` and the value `2026-08-05`

#### Scenario: Every advanced member listed

- **WHEN** a bundle pipeline declares `advanced.rows_per_scan: 500` and `advanced.sample_fraction: 0.5`
- **THEN** `env_specific` holds an entry for each, with `kept: false` on a new pipeline

#### Scenario: A target's tuning survives an update

- **GIVEN** an existing pipeline with `trigger.cron` `0 */30 * * * *`, `advanced.rate_rpm: 20` and `transform.model` `model-b`
- **WHEN** a bundle declaring `0 */10 * * * *`, `rate_rpm: 60`, `model-a` and the same preset, and a changed `transform.outputs`
  expression, is imported with `OVERWRITE`
- **THEN** the pipeline is re-declared with the bundle's outputs and keeps `0 */30 * * * *`, `rate_rpm: 20` and `model-b`, and the
  three `env_specific` items carry `target_value` and `kept: true`
- **AND WHEN** the only difference is those three values
- **THEN** the entry is `SKIP` with three `not_applied` items of kind `target_owned`

#### Scenario: A pull pipeline's connection and times survive an update

- **GIVEN** an existing `pull` pipeline with `source.connection` `core-b`, `max_age` `5m` and `confirm_after` `150s`
- **WHEN** a bundle declaring `dial-core`, `3m`, `90s` and one more mapped column is imported with `OVERWRITE`
- **THEN** the pipeline is re-declared with the bundle's `columns` and keeps `core-b`, `5m` and `150s`, and the three `env_specific`
  items carry `kept: true`

#### Scenario: A changed preset takes the bundle's binding

- **WHEN** a bundle switches an existing pipeline from preset `chat_completion` to `dial_app_route` with a `model` and `route`, and is
  imported with `OVERWRITE`
- **THEN** the pipeline is re-declared with the bundle's preset, model and route, and their `env_specific` items carry
  `kept: false`

#### Scenario: A table's TTL survives an update

- **WHEN** a bundle table's `ttl` differs from the existing table's and its description changed, and it is imported with `OVERWRITE`
- **THEN** the table's description is updated, its TTL is unchanged, and its `env_specific` `ttl` item carries `kept: true`

### Requirement: Instance settings do not travel

A bundle SHALL NOT carry instance settings (see [instance-settings](../instance-settings/spec.md)): not the `app-routes` or
`pull-sources` allowlist, and not `sessions-source`. They configure the instance a bundle is imported into, not
a table or a pipeline. The import validation pass SHALL arm each imported pipeline against the target's own
settings, so a `dial_app_route` pipeline whose `(model, route)` pair the target's `app-routes` setting does
not list SHALL be reported `armable: false`, with an `arm_problems` entry naming `app-routes`. A `pull` pipeline whose
connection and path the target's `pull-sources` does not list SHALL be reported the same way, naming `pull-sources`. The import SHALL
still create that pipeline, disabled like every other. Allowing the pair on the target makes it
armable without a new import.

#### Scenario: An imported route pipeline whose pair is not allowed is not armable

- **GIVEN** a bundle holding a `dial_app_route` pipeline declaring `(insights-app, insights)`, and a target
  whose `app-routes` setting does not list that pair
- **WHEN** `/import/preview` runs the bundle
- **THEN** the pipeline entry reports `import_action` `CREATE`, `armable: false` and an `arm_problems` entry
  naming `app-routes`

#### Scenario: An imported pull pipeline whose source is not allowed is not armable

- **GIVEN** a bundle holding a `pull` pipeline, and a target with no `pull-sources` setting
- **WHEN** `/import/preview` runs the bundle
- **THEN** the pipeline entry reports `armable: false` and an `arm_problems` entry naming `pull-sources`

#### Scenario: Allowing the pair on the target makes it armable

- **GIVEN** the same bundle, after `PUT /v1/settings/app-routes` lists `(insights-app, insights)` on the target
- **WHEN** `/import/preview` runs the bundle again
- **THEN** the pipeline entry reports `armable: true`

### Requirement: Import order and access

Import SHALL apply objects in dependency order: source tables, then enrichment tables, then `pull` pipelines, then `enrich`
pipelines, then `aggregate` pipelines, and then, when called with `include_access=true`, access (see "Access import"). Without `include_access` import SHALL write
no access: every table it creates has no access entry, so until an operator grants access with
`PUT /v1/tables/{name}/access?role=<role>` only callers holding the global privileges can see or read a created source. A created
enrichment has no read-side access of its own: it is readable at once by every caller that may read its source, which may be a table
the target already had and had granted, subject to that source's column policies (see
[table-access-control](../table-access-control/spec.md)).

#### Scenario: Imported table has no grants

- **WHEN** a table that has access entries on the source is imported without `include_access`, whether or not it was exported with it
- **THEN** `GET /v1/tables/{name}/access` on the target returns an empty `roles` object

#### Scenario: An imported enrichment of an existing source follows its grants

- **GIVEN** a target on which `analytics-viewers`' entry on `dial_usage_log` carries `read` with no column policy
- **WHEN** a bundle creating an enrichment of `dial_usage_log` is imported
- **THEN** a caller carrying only `analytics-viewers` reads the new enrichment's non-sensitive columns at once, and
  `GET /v1/tables/{name}/access` on the enrichment returns an empty `roles` object
