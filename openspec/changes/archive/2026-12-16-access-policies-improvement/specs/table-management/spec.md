## MODIFIED Requirements

### Requirement: Read and list table definitions

The system SHALL expose `GET /v1/tables/{name}` returning a single definition including its current
`columns` (404 if absent) and `GET /v1/tables` returning all definitions — sources and enrichments —
as a response object (not a bare array). Listing SHALL use a stable order. Each list
item SHALL carry a `column_count` field: the number of exposed columns of that table, equal to the
length of the `columns` array `GET /v1/tables/{name}` returns for the same table (`0` for a
definition with no exposed columns yet); `column_count` SHALL NOT appear on the single-get response.
Physical columns the catalog does not register — such as an enrichment's grain key or its alignment
column — SHALL NOT appear in the
exposed `columns` and SHALL NOT be counted by `column_count`; a reserved `_`-prefixed column a seeded
table registers (`dial_usage_log`'s `_ingested_at` and `_source_file`) is exposed and counted like any
other. Each exposed column SHALL carry its optional
user-friendly `display_name` (absent/null when unset), its optional identifying `tag` (absent/null
when unset), its `sensitive` flag (default `false` when unset), its `heavy` flag (default `false`
when unset — see "Heavy column metadata"), and — for an `array`-typed column —
its `element_type` (absent/null for non-array columns). Each returned definition SHALL
carry its `system` flag (default `false` when unset) so operators can see which tables are protected
from modification, and its `write` discipline so operators can see how a write to an existing key
behaves. Each returned definition SHALL also carry its `identity_column` and
`version_column` — the pair defining a source's total order for the governed incremental scan — each
absent when the definition has none, so a consumer can tell which column identifies a row, which column
carries its version, and therefore whether the table is scannable at all.

The table-management read surface SHALL NOT be filtered at column granularity. Once the caller may get the
table (see "Catalog reads require a table privilege"), `columns` SHALL list every catalog-exposed column, a
`sensitive` column included with its flag, and `column_count` SHALL count every one of them. The caller's
read-column policy (see [table-access-control](../table-access-control/spec.md), "Per-role column policies") and the
`sensitive` classification SHALL neither hide a column nor reduce `column_count`: they decide what the caller may
query, which `permissions.columns_restricted` reports (see "Table responses carry caller-effective permissions"),
not what a definition shows. There is no redacted placeholder, and `column_count` SHALL still equal the length of
the `columns` array the same caller receives. An operator auditing or managing sensitivity therefore needs nothing
beyond the management privilege that shows it the table. The definition's structural fields (`ordering_key`,
`partition_by`, `grain_key`, `identity_column`, `version_column`, `ttl`) SHALL NOT be filtered: they are returned as
stored. Physical columns the catalog does not register stay out of `columns` as stated above.

#### Scenario: Get a definition with its columns

- **WHEN** `GET /v1/tables/{name}` is called for an existing definition
- **THEN** the response is 200 with the definition's `name`, `description`, `type`, `write`, `status`,
  `system` flag, structural fields (`ordering_key`/`partition_by` or
  `source_table`/`grain_key`/`cardinality`), its `identity_column`/`version_column` when it has them,
  and its exposed `columns`

#### Scenario: A seeded source reports its scan metadata

- **WHEN** `GET /v1/tables/dial_usage_log` is called
- **THEN** the response carries `identity_column: "event_id"` and `version_column: "_ingested_at"`, the
  values its migration seeded

#### Scenario: A definition without scan metadata omits both fields

- **WHEN** `GET /v1/tables/{name}` is called for a definition that declares neither column
- **THEN** `identity_column` and `version_column` are absent from the response, and the read succeeds

#### Scenario: Get an unknown definition

- **WHEN** `GET /v1/tables/{name}` is called for a name not in the catalog
- **THEN** the response is 404 with error code `not_found`

#### Scenario: System flag is returned

- **WHEN** `GET /v1/tables/{name}` is called for `dial_usage_log` (a seeded system table) and for a
  user-created table
- **THEN** the seeded table's response carries `system=true` and the user-created table's response
  carries `system=false`

#### Scenario: Array column element type is returned

- **WHEN** a table has a column of `type=array` with `element_type: "string"` (declared via
  `POST /v1/tables/{name}/schema` or via `PATCH add`, or the backfilled
  `dial_usage_log.execution_path`) and `GET /v1/tables/{name}` is called
- **THEN** that column in the response carries `type: "array"` and `element_type: "string"`, while
  non-array columns carry a null/absent `element_type`

#### Scenario: Column display name declared in the schema is returned

- **WHEN** a source's schema (`POST /v1/tables/{name}/schema`) declares a column carrying a
  `display_name` and the table is materialized, then `GET /v1/tables/{name}` is called
- **THEN** that column in the response carries the declared `display_name`, while columns that did not
  declare a display name carry a null `display_name`

#### Scenario: Column tag declared in the schema is returned

- **WHEN** a source's schema (`POST /v1/tables/{name}/schema`) declares a column carrying a `tag`
  and the table is materialized, then `GET /v1/tables/{name}` is called
- **THEN** that column in the response carries the declared `tag`

#### Scenario: Column sensitive flag declared in the schema is returned

- **WHEN** a source's schema (`POST /v1/tables/{name}/schema`) declares a column with
  `sensitive: true` and the table is materialized, then `GET /v1/tables/{name}` is called
- **THEN** for a caller holding `TABLE_GET` on the table, that column in the response carries
  `sensitive: true`, while columns that did not declare the flag carry `sensitive: false`

#### Scenario: A caller without the clearance does not see the sensitive column

- **GIVEN** a table with three columns, one of them `sensitive`
- **WHEN** a caller holding `TABLE_GET` on it and no `TABLE_READ` calls `GET /v1/tables/{name}` and
  `GET /v1/tables`
- **THEN** the single-get `columns` array lists all three columns, the sensitive one with `sensitive: true`, and the
  list item carries `column_count: 3`
- **AND WHEN** a caller holding `TABLE_GET` and `TABLE_READ` with the `non_sensitive` read-column policy calls the
  same endpoints
- **THEN** it too sees all three columns and `column_count: 3`

#### Scenario: A column-restricted caller's count matches its columns

- **GIVEN** a table with columns `a`, `b`, `c` and `s`, `s` sensitive, and an entry for role `X` with `get`, `read`
  and `columns` `["a", "s"]`
- **WHEN** a caller carrying only `X` calls `GET /v1/tables/{name}` and `GET /v1/tables`
- **THEN** the single-get `columns` array lists `a`, `b`, `c` and `s`, the list item carries `column_count: 4`, and
  both carry `permissions.columns_restricted: true`

#### Scenario: Column heavy flag declared in the schema is returned

- **WHEN** a source's schema (`POST /v1/tables/{name}/schema`) declares a column with `heavy: true`
  and the table is materialized, then `GET /v1/tables/{name}` is called
- **THEN** that column in the response carries `heavy: true`, while columns that did not declare the
  flag carry `heavy: false`

#### Scenario: List includes both table types

- **WHEN** `GET /v1/tables` is called
- **THEN** the response object lists every definition, including enrichment definitions and
  `upsert_by_key` sources, in a stable order

#### Scenario: List items carry the exposed-column count

- **WHEN** a source's schema (`POST /v1/tables/{name}/schema`) declares 3 columns and the table
  is materialized, then `GET /v1/tables` is called
- **THEN** that source's list item carries `column_count: 3` and no `columns` array

#### Scenario: Column count is zero for a column-less definition

- **WHEN** an enrichment is created (a grain shell with no exposed columns yet) and `GET /v1/tables`
  is called
- **THEN** that enrichment's list item carries `column_count: 0`

#### Scenario: Column count tracks schema evolution

- **WHEN** a table's schema is patched to add one column and drop one column, then `GET /v1/tables`
  is called
- **THEN** the table's `column_count` equals the length of the `columns` array returned by
  `GET /v1/tables/{name}`

#### Scenario: Column count absent on single-get

- **WHEN** `GET /v1/tables/{name}` is called for an existing definition
- **THEN** the response carries the `columns` array and no `column_count` field

### Requirement: Per-table mutations honor role-based access

The per-table mutating endpoints SHALL be authorized by the privilege each requires, held globally or
granted on that table as defined by the `table-access-control` capability: row writes
(`POST /v1/tables/{name}/rows`) require `TABLE_WRITE`, and the schema/metadata mutations — define +
materialize (`POST /v1/tables/{name}/schema`), live schema PATCH
(`PATCH /v1/tables/{name}/schema`), and definition update (`PUT /v1/tables/{name}`) — require
`TABLE_MODIFY`. Both schema endpoints SHALL require the same privilege; they SHALL NOT differ in
reachability as they do today.

Anything that touches sensitivity SHALL be authorized by `TABLE_MODIFY` on the table alone, held globally or
granted on it (see `authentication`). That covers changing a column's `sensitive` flag
in either direction, declaring a column `sensitive` on `add` or `POST .../schema`,
and renaming, dropping or updating a column that is already `sensitive`. There is no sensitivity clearance:
`TABLE_GRANT` SHALL be neither required nor sufficient for any of it, and neither `TABLE_READ` nor a read-column
policy admitting the column SHALL be required. A mutation SHALL therefore be authorized by `TABLE_MODIFY` alone
whether or not it touches a sensitive column or a `sensitive` flag. Changing a column's flag SHALL NOT edit an
explicit column list that names the column (see [table-access-control](../table-access-control/spec.md),
"Per-role column policies"): the list stays a deliberate grant of that column.

Table create (`POST /v1/tables`) SHALL require `TABLE_CREATE` and delete
(`DELETE /v1/tables/{name}`) SHALL require `TABLE_DELETE`; both are global-only privileges and SHALL
NOT be authorizable by any per-table grant. `system`-owned table protection SHALL take precedence: a
`system` table SHALL reject every modifying operation regardless of any privilege or grant.

#### Scenario: Access role authorizes a row write

- **GIVEN** a non-system table whose `write` access list contains the caller's provider role
- **WHEN** the caller inserts rows
- **THEN** the write succeeds

#### Scenario: A modify role authorizes defining the schema

- **GIVEN** a non-system `PENDING` table whose `modify` access list contains the caller's provider
  role
- **WHEN** the caller `POST`s its schema to `POST /v1/tables/{name}/schema`
- **THEN** the request is authorized and the table is materialized

#### Scenario: A modify grant does not authorize changing sensitivity

- **GIVEN** a non-system table with a `sensitive` column `employee_name` and a non-sensitive column
  `amount`, on which the entry for the caller's provider role carries `modify` only, and a caller holding no
  global privilege
- **WHEN** the caller sends `PATCH /v1/tables/{name}/schema` with
  `{"update":[{"name":"employee_name","sensitive":false}]}`
- **THEN** the request succeeds and `employee_name` is no longer sensitive
- **AND WHEN** the same caller sends `{"update":[{"name":"amount","sensitive":true}]}`
- **THEN** the request succeeds and `amount` is sensitive
- **AND WHEN** the same caller patches only `amount`'s `description`
- **THEN** the request succeeds

#### Scenario: A modify grant with the clearance changes sensitivity

- **GIVEN** the same table, with the caller's provider role's entry carrying `modify`, `read` and `columns`
  `{"selector":"non_sensitive"}`
- **WHEN** the caller clears `sensitive` on `employee_name` and sets it on `amount`
- **THEN** both changes are applied, and on its next query the caller reads `employee_name` while `amount` is
  rejected as an unknown field

#### Scenario: Delete is never authorized by an access role

- **WHEN** a caller holding a `modify` grant but not `TABLE_DELETE` deletes the table
- **THEN** the service responds `403 forbidden`

#### Scenario: System table rejects modification despite access roles

- **GIVEN** a `system` table with a `write` access role for the caller's provider role
- **WHEN** the caller inserts rows
- **THEN** the service rejects the modification (system-owned protection)

#### Scenario: A grant privilege alone does not change sensitivity

- **GIVEN** a non-system table with a non-sensitive column `amount`, and a caller holding `TABLE_GRANT` but not
  `TABLE_MODIFY` on it
- **WHEN** the caller sends `PATCH /v1/tables/{name}/schema` with `{"update":[{"name":"amount","sensitive":true}]}`
- **THEN** the response is `403 forbidden` and `amount` stays non-sensitive

#### Scenario: Classifying a column leaves an explicit list that names it unchanged

- **GIVEN** a non-system table with non-sensitive columns `a` and `b`, on which role `Y`'s entry carries `read` and
  `columns` `["a", "b"]`
- **WHEN** a caller holding `TABLE_MODIFY` on the table marks `b` `sensitive: true`
- **THEN** `Y`'s entry still carries `["a", "b"]`, and a caller carrying only `Y` still reads `b`

### Requirement: Modify table schema via PATCH

The system SHALL evolve a **materialized** table's schema at `PATCH /v1/tables/{name}/schema` from a
body carrying `add`, `drop`, `rename`, and `update` column operations and an optional `ttl` member.
The endpoint SHALL be allowed only while the table's `status` is `ACTIVE`; on a `PENDING` or
`FAILED` (not-yet-materialized) table it SHALL be rejected with HTTP 409 (its schema is defined and
materialized via `POST /v1/tables/{name}/schema`). The frozen physical keys (`ordering_key`,
`partition_by`, `grain_key`, `cardinality`) are fixed after materialization, and the table's tag
ordering (`tag_order`) is table catalog metadata set via `PUT /v1/tables/{name}`; none of these
SHALL be members of this body — a frozen-key or `tag_order` member SHALL be rejected with HTTP 422
(this rejection precedes the materialization-state check, so it applies regardless of the table's
status). The `ttl` member is the one mutable physical member of this body.

The `ttl` member SHALL follow merge-patch semantics: **absent or null** SHALL leave the table's
TTL unchanged; a **full object** `{column, interval, unit}` SHALL set or replace it (a
`MODIFY TTL` command); an **empty object `{}`** SHALL remove it (a `REMOVE TTL` command). A
partial `ttl` object (some but not all of `column`/`interval`/`unit`) SHALL be rejected with HTTP
422. Removing when no TTL is stored SHALL be an idempotent no-op: HTTP 200 with no `REMOVE TTL`
command emitted. The TTL `column` SHALL be resolved against the table's columns **after** the
request's own `drop`/`rename`/`add` operations are applied, so a just-added or just-renamed column
MAY be referenced; validation follows the "Table TTL" requirement.

All physical commands of one request SHALL be rendered in the canonical order `drop` → `rename` →
`add` → `ttl` and issued as a **single multi-command ClickHouse `ALTER TABLE` statement** (writer
credential), which ClickHouse validates as a whole: the statement is rejected or applied in its
entirety, so a request with one invalid command SHALL leave the physical table completely
unchanged. On success the Postgres catalog (column mapping and TTL) SHALL be updated in one
transaction. The `update` operation SHALL adjust an existing column's catalog-only metadata — its
`tag`, `display_name`, `sensitive` flag, `heavy` flag, and `description` — and SHALL NOT contribute any
ClickHouse `ALTER` command; a request carrying only `update`s (or only an idempotent TTL removal)
SHALL issue no `ALTER` at all. Each `update` entry declares `{name, tag?, display_name?,
sensitive?, heavy?, description?}`, keyed by the column's current exposed name, and SHALL follow
merge-patch semantics per field: a metadata field that is **absent or null** SHALL leave that
column attribute unchanged; a string field (`tag`, `display_name`, `description`) that is
**present and blank** SHALL clear that attribute; a string field that is **present and non-blank**
SHALL set it (trimmed); and `sensitive`/`heavy`, when **present**, SHALL set that flag to the supplied
boolean. A single `update` entry MAY change several metadata fields at once. Each `add` declares
`{source_name, name, type, element_type?, nullable?, description, display_name?, tag?,
sensitive?, heavy?}` (`sensitive` and `heavy` default to false when omitted; `element_type` is
required iff `type=array`, see "Schema validation"), and an added `type=array` column SHALL
materialize as ClickHouse `Array(<element>)`.

An `update` entry MAY target a just-added or just-renamed column by its resulting exposed name. A
column's `display_name`, `tag`, `sensitive` flag, `heavy` flag, and `description` SHALL all be
preserved across a `rename`. Schema modification SHALL be breaking and immediate (a drop or rename takes effect at
once). A ClickHouse `ALTER` failure SHALL leave the table `ACTIVE` (surfaced via the `ErrorView`
contract, status unchanged) and SHALL NOT transition it to `FAILED` — so a materialized table that
holds data is never reachable by the define-and-materialize `POST .../schema` path (which is
`ACTIVE` → 409); because the statement is single and validated as a whole, a failure leaves no
partially-applied operations, and the catalog is written only after the `ALTER` succeeds. In
`oidc` mode this endpoint SHALL require `TABLE_MODIFY` on the table, held globally or granted on it.

The request SHALL be resolved against every catalog-exposed column of the table, the same set
`GET /v1/tables/{name}` returns to every caller that may get the table, whatever the caller's read-column policy
(see [table-access-control](../table-access-control/spec.md), "Per-role column policies") and whatever the columns'
`sensitive` classification. A column the caller's read-column policy excludes from its queries SHALL be treated
like any other column: a `drop`, a `rename.from`, an `update` or a `ttl.column` naming it SHALL be judged by the
rules of this requirement alone, and a stored TTL on it SHALL be set, replaced or removed under the "Table TTL"
rules alone, with no `column_not_entitled` or `forbidden` refusal. An `update` that supplies a `sensitive` member
(either value), and an `add` that declares `sensitive: true`, SHALL need no privilege beyond `TABLE_MODIFY` (see
"Per-table mutations honor role-based access"). An `add` or `rename.to` whose name collides with an existing
column SHALL be rejected (422, already exists), whether it collides on the exposed name or on the physical one,
and before any `ALTER` is issued. The per-table column limit SHALL count every column.
The system SHALL reject: a type-change of an existing column (422); a drop or rename
of a system column (reserved `_`-prefix), the grain key, or an ordering-key column (422); a `drop`
of the column the table's stored TTL references (422 — remove or repoint the TTL in a prior
request first, even if the same request also carries a `ttl` member); an `update` of a column that
is not an exposed column of the table after the request's own add/drop/rename operations are
applied (422); a duplicate `update` of the same column within one request (422); and any operation
on a table not in the catalog (404).

The system SHALL also reject a `drop` or a `rename` of a **source** column that any `ACTIVE`
enrichment of that source names as its `grain_key` (422, naming the enrichment). The enrichment join
fires on the shared physical name (`source.grain_key = enrichment.grain_key`, see "Grain-based
enrichment join with enforced cardinality"), the enrichment side of that name is that table's ordering
key and therefore immutable, and a Class-1 pipeline's target is keyed on it — so the operation would leave
the join referencing a column that no longer exists, with no repair available on either side.

The system SHALL reject a `rename` of an **enrichment's provenance column** — a column whose physical
name is one of `pipeline_generation`, `model`, `enriched_at`, `group_version`, `truncated` or
`evaluator_version` (see "Provenance columns are injected into an enrichment's schema definition") —
with HTTP 422. The write path stamps provenance by its canonical name and silently skips a name the
target does not carry, so a rename would move the stamped values under the new name while every later
row went unstamped, with no error anywhere. The converse is rejected the same way: a `rename` whose `to`
is a provenance name, which a `drop` in the same or an earlier request may have freed, would have the
pipeline's stamps written over that column's own values. A `drop` of a provenance column SHALL remain allowed: it is
an explicit opt-out of that lineage value (the only way to remove the three columns a Class-1 target
can never populate), and the startup reconciler restores `pipeline_generation`, empty, on a dropped
enrich target. The rule is enrichment-only: a source column that happens to share a provenance name
renames like any other.

**The pipeline dependency guard SHALL resolve readers and writers from stored declarations, and
therefore covers complete declarations only.** Before any DDL is rendered, the endpoint refuses a
`drop` or a `rename` of a column that a pipeline **reads** through its input's grain join, or that
receives an output of the pipeline **writing** the enrichment, with HTTP 409 `conflict` naming those
pipelines (the two refusals are owned by
[enrichment-registry](../enrichment-registry/spec.md) and
[aggregate-pipeline](../aggregate-pipeline/spec.md)). Both sides answer the question by reading what
is stored — the declarations' governed fragments and bound inputs for reads, the derived
`output_bindings` for writes — so a declaration that does not yet name a column does not protect it.
Since a declaration may now be stored before it is complete, **an incomplete declaration
under-declares its reads, and a column it will eventually read stays droppable.**

This is stated as a bound rather than closed, because closing it would mean protecting a column on
the strength of a declaration that does not resolve — a fragment that may not parse, against a read
source that may not be declared yet — which is a guard with no way to compute its own answer. The
consequence is bounded on the other side instead: completing such a declaration afterwards **fails at
the declaration gate**, with HTTP 422 naming the column the read source no longer has, rather than
arming a pipeline that silently reads a column that is gone. The cost of the gap is therefore lost
authoring work on a pipeline that never ran — the author repoints or re-declares — and never a wrong
row. A pipeline that was ever armed had a complete declaration, and from that moment its reads are
stored and the guard holds for it as before. The **same bound applies to `DELETE /v1/tables/{name}`**,
whose input and enrichment dependency checks read the same stored declarations (see "Delete a table
definition"); it is stated on both verbs because an under-declared read is reached by either.

**The write side of the guard stays armed throughout authoring**, and that is not incidental: the
declaration gate's derivation half runs on **every** declaration write, armed or not, and never
replaces a derived `output_bindings` it could not re-derive (see
[enrichment-registry](../enrichment-registry/spec.md), "Static governance gate on arming and
execution"). Were it otherwise, an intermediate save of an edit would erase the record of which
columns the pipeline writes, this guard would stop refusing them, and a `drop` would then be applied
to ClickHouse *before* the catalog transaction that re-derives the mapping — leaving the column gone
from the table and present in the catalog, with no operation that repairs the pair.

**The post-DDL re-derivation of a target's output mapping SHALL follow the pipeline's state.** When a
schema patch adds, drops or renames a column of an enrichment, the pipeline targeting it has its
output mapping re-derived in the catalog transaction that follows the `ALTER`. For a **disabled**
pipeline — a draft, stored without the gate — a mapping that no longer re-derives SHALL NOT refuse the
schema patch: the stored `output_bindings` SHALL be kept, and neither `generation` nor `updated_at`
SHALL move, exactly as a draft save derives best-effort. A disabled pipeline's mapping that **does**
re-derive SHALL be rewritten exactly as an enabled pipeline's is: an `llm` pipeline's `generation` and
`updated_at` SHALL be advanced, and a `sql` pipeline's SHALL NOT. For an **enabled** pipeline the refusal SHALL
stay as the backstop it is: a change that leaves an armed pipeline's mapping unresolvable is refused
with HTTP 422 `pipeline_validation_failed` naming the pipeline, since the pre-DDL guard should already
have refused it and committing a schema the armed pipeline cannot write to is the worse outcome.

The system SHALL reject a `drop` of the column named by the table's scan metadata — its
`identity_column` or its `version_column` (422) — since nothing repoints the pair afterwards, leaving
the table advertising a scan column that no longer exists. A `rename` of either column SHALL be
**allowed**, and the catalog's stored `identity_column`/`version_column` SHALL be updated to the renamed
name in the same transaction as the column mapping — the treatment the TTL column already receives.
The rename SHALL NOT invalidate any scan cursor: a cursor carries the tuple's *values* and the source
entity, not the column names, and `RENAME COLUMN` preserves the data. When a source's `version_column`
is repointed this way, every pipeline whose target enrichment reads that source SHALL have its `generation`
and `updated_at` advanced in the same transaction (see
[enrichment-registry](../enrichment-registry/spec.md)), so a runner detecting change by `generation`
refetches the name its scan pages now carry.

A `rename` of the TTL-referenced column SHALL be allowed: ClickHouse rewrites the physical TTL
expression itself, and the catalog's stored TTL column SHALL be updated to the renamed name in the same
transaction. The `update` operation SHALL carry no general column mutability restriction — system,
grain, and ordering-key columns MAY be tagged, given a display name, marked sensitive, marked heavy, or
described — with one exception: an `update` setting `sensitive: true` on the column named by the table's
`identity_column` or `version_column` SHALL be rejected (422). A sensitive cursor column is what the
schema-define contract already refuses (see "Define and materialize a table schema"), because the scan
projects both cursor columns and carries the identity inside its cursor, so every caller whose read-column
policy excludes sensitive columns would be refused the pipeline; permitting it through `update` would undo after
materialization what declaration enforces. The refusal is a structural invariant, not an authorization check: it
holds whatever the caller holds.

#### Scenario: Schema PATCH before materialization is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` is called on a `PENDING` or `FAILED` table
- **THEN** the request is rejected with HTTP 409 (define and materialize the schema first via
  `POST .../schema`)

#### Scenario: A frozen-key member in a PATCH is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` carries `ordering_key`, `partition_by`, `grain_key`, or
  `cardinality`
- **THEN** the request is rejected with HTTP 422 (physical keys are frozen after materialization)

#### Scenario: Dropping a scan-metadata column is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` carries a `drop` of the column named by the table's
  `identity_column` or `version_column`
- **THEN** the request is rejected with HTTP 422 before any `ALTER` is issued, and the table's columns
  and stored scan metadata are unchanged

#### Scenario: Renaming a scan-metadata column repoints the stored pair

- **WHEN** `PATCH /v1/tables/{name}/schema` renames the column named by the table's `identity_column`
  or `version_column`, and no `ACTIVE` enrichment of that source is keyed on it
- **THEN** the rename is applied and the stored `identity_column`/`version_column` reflects the new
  name, so `GET /v1/tables/{name}` returns the renamed column and a subsequent scan of a pipeline over that
  source pages on the renamed column
- **AND** a cursor issued before the rename continues to page correctly, because the cursor carries the
  tuple's values and the source entity rather than the column names

#### Scenario: A column an incomplete declaration will eventually read stays droppable

- **WHEN** `PATCH /v1/tables/{name}/schema` drops an enrichment column while the only pipeline that
  will read it is disabled and its declaration does not yet name it
- **THEN** the drop is accepted, because the guard resolves readers from stored declarations and that
  declaration declares no such read

#### Scenario: Completing that declaration afterwards fails at the gate rather than reading a dropped column

- **WHEN** the author then declares the fragment naming the dropped column and arms or previews the
  pipeline
- **THEN** the request is rejected with HTTP 422 naming the column the read source no longer has, so
  the cost of the gap is the authoring work and never a row derived from a column that is gone

#### Scenario: A complete declaration protects its reads even while disabled

- **WHEN** `PATCH /v1/tables/{name}/schema` drops or renames an enrichment column that a **complete**
  declaration reads through its input's grain join, and that pipeline is disabled
- **THEN** the request is refused with HTTP 409 `conflict` naming that pipeline, and no `ALTER` is
  issued — completeness, not enablement, is what arms this guard

#### Scenario: An intermediate save keeps the written columns protected

- **WHEN** a disabled pipeline whose `output_bindings` were derived is patched with a declaration
  whose outputs do not resolve, and a schema patch then drops one of those bound columns
- **THEN** the drop is refused with HTTP 409 `conflict`, because the declaration write kept the
  derived mapping rather than erasing it

#### Scenario: A schema patch does not fail on a draft whose mapping stops re-deriving

- **GIVEN** a disabled `enrich` pipeline whose outputs do not resolve against its target after a schema
  patch of that target applies
- **WHEN** the catalog transaction re-derives the pipeline's output mapping
- **THEN** the schema patch succeeds, the pipeline's stored `output_bindings` are kept as they were, and
  its `generation` and `updated_at` are unchanged

#### Scenario: A draft whose mapping does re-derive is rewritten as an enabled pipeline's is

- **GIVEN** a disabled `enrich` pipeline whose outputs still resolve against its target after a schema
  patch of that target applies
- **WHEN** the catalog transaction re-derives the pipeline's output mapping
- **THEN** the stored `output_bindings` are replaced by the re-derived mapping
- **AND** an `llm` pipeline's `generation` and `updated_at` are advanced, while a `sql` pipeline's are
  unchanged

#### Scenario: The re-derivation backstop still refuses for an enabled pipeline

- **GIVEN** an enabled `enrich` pipeline whose output mapping a schema patch of its target would leave
  unresolvable, and which the pre-DDL write guard did not catch
- **WHEN** the catalog transaction re-derives the pipeline's output mapping
- **THEN** the schema patch is refused with HTTP 422 `pipeline_validation_failed` naming the pipeline

#### Scenario: A drop or rename of a column an enrichment is keyed on is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` carries a `drop` or a `rename` of a source column that an
  `ACTIVE` enrichment of that source names as its `grain_key`
- **THEN** the request is rejected with HTTP 422 naming that enrichment, before any `ALTER` is issued,
  and the source's columns are unchanged
- **AND** the rejection applies whether or not that column is also the source's `identity_column`

#### Scenario: Marking a scan-metadata column sensitive is rejected

- **WHEN** an `update` entry supplies `sensitive: true` for the column named by the table's
  `identity_column` or `version_column`
- **THEN** the request is rejected with HTTP 422, and the column's `sensitive` flag is unchanged
- **AND** the same `update` supplying a `tag`, `display_name`, `description`, `heavy`, or
  `sensitive: false` for that column is accepted

#### Scenario: A tag_order member in a PATCH is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` carries a `tag_order` member
- **THEN** the request is rejected with HTTP 422 (tag ordering is table metadata, set via
  `PUT /v1/tables/{name}`)

#### Scenario: Set a TTL on a materialized table

- **WHEN** `PATCH /v1/tables/{name}/schema` carries
  `ttl: {column: "created_at", interval: 90, unit: "day"}` for an `ACTIVE` table where
  `created_at` is a declared non-nullable `timestamp` column
- **THEN** the issued `ALTER` contains `MODIFY TTL toDateTime(created_at) + INTERVAL 90 DAY`, the
  catalog stores the TTL, and the response carries `ttl: {column: "created_at", interval: 90,
  unit: "day"}`

#### Scenario: Replace an existing TTL

- **WHEN** a `PATCH` carries a full `ttl` object for a table that already has a TTL
- **THEN** a `MODIFY TTL` reflecting the new value is issued and the catalog value is replaced

#### Scenario: Remove a TTL with an empty object

- **WHEN** a `PATCH` carries `ttl: {}` for an `ACTIVE` table that has a TTL
- **THEN** the issued `ALTER` contains `REMOVE TTL`, the catalog value is cleared, and a
  subsequent `GET /v1/tables/{name}` omits the `ttl` member

#### Scenario: Removing an unset TTL is an idempotent no-op

- **WHEN** a `PATCH` carries `ttl: {}` for a table that has no stored TTL (and no other physical
  operations)
- **THEN** the response is 200 and no ClickHouse `ALTER` is issued

#### Scenario: Absent ttl member leaves the TTL unchanged

- **WHEN** a `PATCH` carrying only column operations (no `ttl` member) is applied to a table with
  a TTL
- **THEN** the stored TTL and the physical TTL are unchanged

#### Scenario: Partial ttl object is rejected

- **WHEN** a `PATCH` carries a `ttl` object with some but not all of `column`, `interval`, `unit`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Columns and TTL change in one statement

- **WHEN** a `PATCH` carries an `add` of a non-nullable `timestamp` column `event_time` and
  `ttl: {column: "event_time", interval: 30, unit: "day"}`
- **THEN** a single `ALTER` statement carrying both the `ADD COLUMN` and the `MODIFY TTL`
  commands is issued, and the TTL references the just-added column

#### Scenario: One invalid command leaves the whole PATCH unapplied

- **WHEN** a `PATCH` carries a valid `add` and an invalid `ttl` (or any command ClickHouse
  rejects), so the single `ALTER` statement fails
- **THEN** the response is an `ErrorView` error, no command of the statement is applied (the
  column is not added), the table stays `ACTIVE`, and the catalog is unchanged

#### Scenario: Drop of the TTL-referenced column is rejected

- **WHEN** a `PATCH` carries a `drop` of the column the table's stored TTL references
- **THEN** the request is rejected with HTTP 422 (remove or repoint the TTL first), regardless of
  any `ttl` member in the same request

#### Scenario: Rename of the TTL-referenced column keeps catalog and table in sync

- **WHEN** a `PATCH` renames the column the table's stored TTL references
- **THEN** the rename is applied (ClickHouse rewrites the TTL expression), and the catalog's
  stored TTL column reflects the new name, so `GET /v1/tables/{name}` returns the renamed column
  in its `ttl` object

#### Scenario: A failed live ALTER leaves the table ACTIVE

- **WHEN** a `PATCH /v1/tables/{name}/schema` request's single ClickHouse `ALTER` fails on an
  `ACTIVE` table that holds data
- **THEN** the response is an `ErrorView` error, the table's `status` remains `ACTIVE` (it does not
  become `FAILED`), and `POST /v1/tables/{name}/schema` continues to reject it with HTTP 409

#### Scenario: Add columns to a materialized enrichment

- **WHEN** `PATCH /v1/tables/{name}/schema` adds valid columns to an `ACTIVE` enrichment
- **THEN** an `ALTER` statement with an `ADD COLUMN` command per column is issued, the column
  mapping is updated, and the response reflects the new columns

#### Scenario: Add an array column

- **WHEN** `PATCH /v1/tables/{name}/schema` adds a column of `type:"array"`, `element_type:"long"`
  to an `ACTIVE` table
- **THEN** an `ALTER TABLE ... ADD COLUMN ... Array(Int64)` is issued and the column mapping records
  the `array` type with element type `long`

#### Scenario: Drop and rename apply immediately

- **WHEN** `PATCH /v1/tables/{name}/schema` drops one column and renames another on an `ACTIVE` table
- **THEN** a single `ALTER` statement carrying the `DROP COLUMN` and `RENAME COLUMN` commands is
  issued and the column mapping is updated

#### Scenario: Type change is rejected

- **WHEN** a `PATCH` attempts to change the `type` of an existing column
- **THEN** the request is rejected with HTTP 422

#### Scenario: System and grain columns are protected

- **WHEN** a `PATCH` attempts to drop or rename a `_`-prefixed system column or an enrichment's grain
  key
- **THEN** the request is rejected with HTTP 422

#### Scenario: An enrichment's provenance column cannot be renamed

- **WHEN** a `PATCH` on an `ACTIVE` enrichment renames a provenance column such as `enriched_at`
- **THEN** the request is rejected with HTTP 422 naming the column, and no ClickHouse `ALTER` is issued

#### Scenario: A column cannot be renamed onto a provenance name

- **WHEN** a `PATCH` on an `ACTIVE` enrichment drops `enriched_at` and renames another column to `enriched_at`
- **THEN** the request is rejected with HTTP 422, and no ClickHouse `ALTER` is issued

#### Scenario: An enrichment's provenance column can be dropped

- **WHEN** a `PATCH` on an `ACTIVE` enrichment drops a provenance column that no pipeline output binds
- **THEN** the column is dropped, and later writes skip that provenance value

#### Scenario: Update changes several metadata fields at once

- **WHEN** a single `update` entry supplies a `tag`, a `display_name`, and `sensitive: true` for an
  existing column
- **THEN** all three attributes are set on that column and no ClickHouse `ALTER` is issued

#### Scenario: Absent metadata field leaves an attribute unchanged

- **WHEN** an `update` entry supplies only a `tag` for a column that already has a `display_name`
- **THEN** the column's `tag` is set and its existing `display_name`, `sensitive` flag, `heavy` flag,
  and `description` are unchanged

#### Scenario: Update toggles the heavy flag without an ALTER

- **WHEN** an `update` entry supplies `heavy: true` for an existing column, and a later request
  supplies `heavy: false` for the same column
- **THEN** the flag is set and then cleared, no ClickHouse `ALTER` is issued by either request, and
  wildcard projections on the query surface follow the current value

#### Scenario: Blank metadata field clears an attribute

- **WHEN** an `update` entry supplies a blank (`""`) `tag`, `display_name`, or `description` for a
  column that currently has that attribute set
- **THEN** that attribute is cleared, and no ClickHouse `ALTER` is issued

#### Scenario: Metadata survives a rename

- **WHEN** a `PATCH` `update`s an existing column's `tag`, `display_name`, `sensitive` flag, `heavy`
  flag, and `description`, then a later `PATCH` renames that column
- **THEN** all five attributes are preserved under the rename, none of which issues a ClickHouse
  `ALTER`

#### Scenario: Update of an unknown column is rejected

- **WHEN** an `update` entry names a column that is not an exposed column of the table (after the
  request's own add/drop/rename operations are applied)
- **THEN** the request is rejected with HTTP 422

#### Scenario: Duplicate update of the same column is rejected

- **WHEN** two `update` entries in one request name the same column
- **THEN** the request is rejected with HTTP 422

#### Scenario: A modify access role authorizes a non-admin schema change

- **WHEN** a caller holding no global privilege but a matching `modify` grant on an `ACTIVE` table
  `PATCH`es its schema
- **THEN** the modification is authorized and processed

#### Scenario: A hidden sensitive column is unknown to a caller without the clearance

- **GIVEN** an `ACTIVE` table with a `sensitive` column `employee_name`, and a caller holding
  `TABLE_MODIFY` on it whose read-column policy is `non_sensitive`, or who holds no `TABLE_READ` at all
- **WHEN** the caller `PATCH`es `{"update":[{"name":"employee_name","description":"Employee"}]}`, then
  `{"rename":[{"from":"employee_name","to":"full_name"}]}`, then `{"drop":["full_name"]}`
- **THEN** each request is applied, the renamed column keeps `sensitive: true` until it is dropped, and no request
  is refused as naming an unknown column

#### Scenario: Adding a sensitive column needs the clearance

- **WHEN** a caller holding `TABLE_MODIFY`, and neither `TABLE_READ` nor `TABLE_GRANT`, `PATCH`es an `add` declaring
  a column with `sensitive: true`
- **THEN** the column is added and flagged sensitive, and `GET /v1/tables/{name}` lists it to that caller

#### Scenario: A name collision with a hidden column is still refused

- **WHEN** a caller holding `TABLE_MODIFY` whose read-column policy excludes a sensitive column `add`s a column
  whose exposed name equals that column's, where the two physical names differ, or `rename`s another column onto
  that name
- **THEN** the request is rejected with 422 as a name that already exists, no `ALTER` is issued, and the
  table is unchanged

#### Scenario: A TTL cannot reach a hidden column

- **GIVEN** an `ACTIVE` table with a non-nullable sensitive `timestamp` column `birth_date`, and a caller holding
  `TABLE_MODIFY` whose read-column policy excludes it
- **WHEN** the caller `PATCH`es `{"ttl":{"column":"birth_date","interval":1,"unit":"day"}}`
- **THEN** the issued `ALTER` contains a `MODIFY TTL` on `birth_date` and the catalog stores the TTL
- **AND WHEN** the same caller then sends `{"ttl":{}}`
- **THEN** the issued `ALTER` contains `REMOVE TTL` and the TTL is cleared

#### Scenario: A TTL on a policy-hidden column is refused column_not_entitled

- **GIVEN** an `ACTIVE` table whose stored TTL is on a `timestamp` column `c` that the explicit column list of the
  caller's role excludes, and a caller holding `TABLE_MODIFY` on the table
- **WHEN** the caller sends `{"ttl":{}}`, and separately a full `ttl` object naming another non-nullable
  `timestamp` column
- **THEN** each request is applied under the "Table TTL" rules, and neither is refused `column_not_entitled` or
  `forbidden`

### Requirement: Schema validation

The system SHALL validate every physical-schema definition before persisting or issuing DDL — the
define-and-materialize `POST /v1/tables/{name}/schema` and the live `PATCH /v1/tables/{name}/schema` —
rejecting invalid requests with HTTP 422. Validation SHALL cover: table and column names match the
snake_case identifier grammar `^[a-z][a-z0-9_]*$` (≤ 64 chars) and do not use the reserved `_`-prefix
(which is for system columns); a table name is not one of the schema names the SQL surface uses —
`adas` and `information_schema` — since SQL resolves a one-part name against schemas before tables, so
such an entity could not be reached as `FROM <name>` while discovery went on listing it
(see sql-query-translation, "Entity names resolve schema-qualified as well as bare"); a source declares at least one column and a non-empty `ordering_key`,
and its `ordering_key`/`partition_by` reference declared columns and every column so named is
**non-nullable** — ClickHouse refuses both a nullable sorting key and a nullable partition key while
its `allow_nullable_key` setting is off (ADAS never enables it), so a schema naming a `nullable: true`
column in either place could not materialize; a source's optional `identity_column`
and `version_column`, when declared, each reference a non-nullable, non-`sensitive` column of that table
and the `version_column` is declared `timestamp` — except that an `upsert_by_key` source MAY name the
ReplacingMergeTree version `_updated_at` as its `version_column`, the engine's own version column, which
such a table physically carries and an `append` source does not; an
enrichment declares neither member; an enrichment's `grain_key` is
required and is a declared column of its `source_table`; exposed column `name`s are unique within a single table
(cross-table collisions across a source and its enrichments are NOT rejected — enrichment columns are
surfaced under table-qualified flat names, so a source column and an enrichment column, or two
enrichments, may share a bare `name`); a `type=array` column declares a required `element_type` naming
a scalar element type ∈ {`string`, `integer`, `long`, `decimal`, `boolean`, `date`, `timestamp`,
`uuid`} — an `array` column without an `element_type`, an `element_type` on a non-`array` column, and
an `element_type` of `array` (nested arrays) or `object` SHALL each be rejected; an `array` column
SHALL always be non-nullable (ClickHouse has no `Nullable(Array(...))`): an explicit `nullable: true`
on an `array` column SHALL be rejected, and an omitted `nullable` SHALL resolve to `false` for an
`array` column even on an enrichment (whose other columns default nullable); `object` maps to
ClickHouse `JSON`; a column's optional `tag` is a free-form label of at most 64 characters (no
identifier grammar imposed) — a blank tag is treated as absent, and tags need NOT be unique within a
table; a column's optional `display_name` is free-form text of at most 128 characters (no identifier
grammar imposed) — a blank display name is treated as absent, and display names need NOT be unique
within a table; and a column's optional `description` is free-form text of at most 1024 characters (no
identifier grammar imposed) — a blank description is treated as absent, and descriptions need NOT be
unique within a table.

A source's `partition_by` MAY name a `sensitive` column: read-column policies, which consult `sensitive`, gate who
may read a column's values through ADAS, and ADAS returns only the partition column's name (in `partition_by`),
never the partition values, so partitioning on a sensitive column discloses nothing those policies do not
already protect — unlike `identity_column` and `version_column`, which the scan projects into every page
and cursor and which are therefore refused as sensitive.

#### Scenario: Non-snake_case or reserved-prefix name is rejected

- **WHEN** a `POST .../schema` or a `PATCH` declares a table or column name that is not snake_case or begins
  with `_`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Schema without an ordering key is rejected

- **WHEN** `POST /v1/tables/{name}/schema` declares `columns` for a source but no `ordering_key`
- **THEN** the request is rejected with HTTP 422 and nothing is persisted (the table stays `PENDING`)

#### Scenario: Nullable ordering key column is rejected

- **WHEN** `POST /v1/tables/{name}/schema` declares a source whose `ordering_key` names a column
  declared `nullable: true`
- **THEN** the request is rejected with HTTP 422 naming the field and the column, and nothing is
  persisted and no ClickHouse DDL is issued (the table stays `PENDING`/`FAILED`)

#### Scenario: Nullable partition_by column is rejected

- **WHEN** `POST /v1/tables/{name}/schema` declares a source whose `partition_by` names a column
  declared `nullable: true`
- **THEN** the request is rejected with HTTP 422 naming the field and the column, and nothing is
  persisted and no ClickHouse DDL is issued (the table stays `PENDING`/`FAILED`)

#### Scenario: Sensitive partition_by column is accepted

- **WHEN** `POST /v1/tables/{name}/schema` declares a source whose `partition_by` names a non-nullable
  `date` or `timestamp` column declared `sensitive: true`, by a caller holding `TABLE_MODIFY` on the table
- **THEN** the request is accepted and the table materializes partitioned by that column, and the
  column stays sensitive on every read surface

#### Scenario: An enrichment's grain key over a nullable source column is accepted

- **WHEN** `POST /v1/tables/{name}/schema` declares an enrichment whose `grain_key` names a column of
  its `source_table` that the source declares `nullable: true`
- **THEN** the request is accepted and the enrichment materializes with its grain column non-nullable —
  the enrichment's own physical grain column is always non-nullable regardless of the source column's
  flag, so ClickHouse has no nullable key to refuse

#### Scenario: User-declared array column is accepted

- **WHEN** a `POST .../schema` or a `PATCH add` declares a column of `type=array` with `element_type: "string"`
- **THEN** the request is accepted and the column materializes as ClickHouse `Array(String)`

#### Scenario: Array column without an element type is rejected

- **WHEN** a `POST .../schema` or a `PATCH add` declares a column of `type=array` with no `element_type`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Element type on a non-array column is rejected

- **WHEN** a `POST .../schema` or a `PATCH add` declares a non-`array` column carrying an `element_type`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Nested or object array element is rejected

- **WHEN** a `POST .../schema` or a `PATCH add` declares a column of `type=array` with `element_type` of `array`
  or `object`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Explicitly nullable array column is rejected

- **WHEN** a `POST .../schema` or a `PATCH add` declares a column of `type=array` with `nullable: true`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Array column on an enrichment resolves non-nullable

- **WHEN** a `PATCH add` adds a `type=array` column with an omitted `nullable` to an enrichment
- **THEN** the column is persisted and materialized as non-nullable `Array(<element>)`, even though
  omitted `nullable` defaults to nullable for the enrichment's other columns

#### Scenario: Column tag longer than the limit is rejected

- **WHEN** a `POST .../schema`, `PATCH add`, or `PATCH update` declares a column `tag` longer than 64
  characters
- **THEN** the request is rejected with HTTP 422

#### Scenario: Column display name longer than the limit is rejected

- **WHEN** a `POST .../schema`, `PATCH add`, or `PATCH update` declares a column `display_name` longer than
  128 characters
- **THEN** the request is rejected with HTTP 422

#### Scenario: Column description longer than the limit is rejected

- **WHEN** a `POST .../schema`, `PATCH add`, or `PATCH update` declares a column `description` longer than
  1024 characters
- **THEN** the request is rejected with HTTP 422

#### Scenario: Duplicate tags within a table are accepted

- **WHEN** a `POST .../schema` or `PATCH` results in two columns of the same table carrying the same `tag`
- **THEN** the request is accepted (tags are non-unique identifying labels)

#### Scenario: Duplicate display names within a table are accepted

- **WHEN** a `POST .../schema` or `PATCH` results in two columns of the same table carrying the same
  `display_name`
- **THEN** the request is accepted (display names are non-unique)

#### Scenario: Duplicate exposed name within a single table is rejected

- **WHEN** a `POST .../schema` or `PATCH` would result in two columns of the same table sharing an exposed
  `name`
- **THEN** the request is rejected with HTTP 422

#### Scenario: Same exposed name across a source and its enrichments is accepted

- **WHEN** an enrichment schema operation exposes a `name` already exposed by its source or a sibling
  enrichment
- **THEN** the operation is accepted, and the columns are surfaced as distinct table-qualified flat
  fields in the source's flattened query schema

### Requirement: Define and materialize a table schema

The system SHALL expose `POST /v1/tables/{name}/schema` to define the complete physical schema of a
not-yet-materialized table AND materialize it (issue `CREATE TABLE`, flip to `ACTIVE`) in a single
call. The endpoint SHALL be allowed only while the table's `status` is `PENDING` or `FAILED`; on an
already `ACTIVE` (materialized) table it SHALL be rejected with HTTP 409 (a materialized schema evolves
through `PATCH /v1/tables/{name}/schema`).

The request body SHALL carry the table's physical schema: `columns` (the exposed columns, each
`{source_name, name, type, element_type?, nullable?, description?, display_name?, tag?, sensitive?,
heavy?}`)
plus the physical keys for the table's kind — `ordering_key`, optional `partition_by`, and the optional
scan-metadata pair `identity_column`/`version_column` for a
`source`; `grain_key` and optional `cardinality` for an `enrichment` — and an optional `ttl`
declaration `{column, interval, unit}` (see "Table TTL" for its validation and rendering rules).
The `name`, `type`, `write`, and `source_table` (identity/relationship) SHALL NOT appear in this body
(they are set and fixed by `POST /v1/tables`).

`identity_column` and `version_column` are the pair the governed incremental scan pages a source by (see
[enrichment-runtime](../enrichment-runtime/spec.md)).

A `source` MAY declare them, and a source that declares neither is simply **not scannable** — the scan
answers 400 naming the missing configuration (see
[enrichment-runtime](../enrichment-runtime/spec.md)), and every other operation on the table is unaffected.
Declaring them SHALL NOT be required, because the identity half cannot always be declared truthfully: a
rollup's row identity is its whole `ordering_key`, so a source keyed on several columns has no single column
that is unique per row. Requiring one would only ever have produced a declaration naming part of the key,
and a repeated cursor tuple makes keyset paging **skip** rows rather than report anything — the failure the
pair exists to prevent. Such a table SHOULD therefore declare neither member and be scanned, if at all, on
a single-column grain.

When declared, each SHALL be a column the scan can actually page by. The system SHALL reject anything else
with HTTP 422:

- each SHALL reference a column declared in the same request — except that an `upsert_by_key` source MAY
  name the ReplacingMergeTree version `_updated_at`, the engine's own version column, which such a table
  physically carries and an `append` source does not (naming it on an `append` source SHALL be rejected
  with a message naming the write discipline, not merely "not a declared column");
- the `version_column` SHALL be declared `timestamp`: the scan orders and safety-lags a source by this
  column as a millisecond timestamp (`toUnixTimestamp64Milli(version)` compared against `now64(3)`), which
  no other declarable type answers;
- neither SHALL be nullable: a `NULL` makes both the safety-lag predicate and the keyset tuple compare
  `NULL`, so such a row would be silently absent from every page rather than reported;
- neither SHALL be `sensitive`: the scan projects both cursor columns and carries the identity inside its
  cursor, so a rule over that source could be operated only by a caller entitled to sensitive columns.

Those are the properties this endpoint can see, and a source declaring the pair is therefore *shaped* for
the scan — not proven correct for it. That the version column is assigned at ingest, monotonic and never
backdated, and that the identity column is unique per row, remain the declaring caller's promise: they are
physical facts about ingest, and the scan's exactly-once guarantee rests on them. That the promise is
optional is what keeps it meaningful — a caller declares the pair when it holds, rather than to satisfy a
required field.

An `enrichment` SHALL declare NEITHER member (422 for either, naming it): it is keyed on its `grain_key`,
and its row version is the `ReplacingMergeTree` column the platform stamps, so neither name could resolve
to anything the caller declared. An omitted member SHALL leave any stored value unchanged, so re-posting a
`FAILED` table's schema never silently clears one.

The system SHALL validate the schema — both completeness for the table's kind and internal consistency
(see "Schema validation") — before persisting anything or issuing any ClickHouse DDL: a `source` SHALL
have at least one column and a non-empty `ordering_key` whose columns (and `partition_by` column, if
any) are present; an `enrichment` SHALL have a `grain_key` that is a declared column of its
`source_table` and MAY have zero user columns; a `ttl`, when present, SHALL satisfy the "Table TTL"
constraints (declared non-nullable `date`/`timestamp` column, positive `interval`, valid `unit`). An
incomplete or inconsistent schema SHALL be rejected with HTTP 422, leaving the definition untouched
(still `PENDING`/`FAILED`, nothing persisted).

On a valid schema the system SHALL persist the columns + keys (and the `ttl`, when declared) and
issue a single ClickHouse `CREATE TABLE` (writer credential), with the engine selected from the
definition's `type` and `write` discipline (see "Table write discipline") — an `append` `source` as
`MergeTree ORDER BY (ordering_key)`, an `upsert_by_key` `source` as
`ReplacingMergeTree(_updated_at) ORDER BY (ordering_key)`, an `enrichment` as
`ReplacingMergeTree(_updated_at)` with `ORDER BY (grain_key)` carrying its grain-key and system
columns (with `PARTITION BY` when a source's `partition_by` is set) — every version-collapsing engine
rendering its version column as `_updated_at DateTime64(3) DEFAULT now64(3)` so that every
write is stamped server-side and duplicate writes for the same key collapse to the latest on a
`final=1` read — an ordering at the stamp's millisecond resolution, so writes of one key landing inside
a single millisecond tie and a tie leaves the surviving row unspecified (see `data-sync`'s "Supported
ClickHouse server version" for the client setting this depends on) — with a `TTL` clause appended when a `ttl` is declared — and flip
the definition to `status=ACTIVE`, returning the materialized definition. A `type=array` column SHALL
materialize as ClickHouse `Array(<element>)`. A `type=timestamp` column SHALL materialize as
`DateTime64(3, 'UTC')` — the zone SHALL be declared rather than left to the ClickHouse server's, because
the read path converts the zoneless value the driver surfaces to epoch milliseconds at UTC, and a time
bucket materialized into such a column would otherwise re-bucket on read in the server's zone rather than
the one it was computed in. If the `CREATE TABLE` reports a failure but the table did not exist before
it and exists on the primary afterwards with every declared column at its declared type, the primary executed it: the definition SHALL be set to
`status=ACTIVE` and no `DROP` issued, because the other replicas apply it from the database log (see
[clickhouse-replication](../clickhouse-replication/spec.md)). If it reports that the table already exists
when it did not before, with another schema, a concurrent call created it: the error SHALL be returned with no
`DROP` and no status change. Otherwise, if the `CREATE TABLE` fails or
its outcome is ambiguous (e.g. a timeout under which ClickHouse may still create the table), the system
SHALL issue a best-effort `DROP TABLE IF EXISTS`, set the definition to `status=FAILED`, and return an
error using the `ErrorView` contract without leaking ClickHouse internals; a `FAILED` table MAY be
re-posted (with its full schema) to retry. In `oidc` mode the endpoint SHALL require `TABLE_MODIFY`, held
globally or granted on the table, and a `system`-owned table SHALL reject it with HTTP 409 whatever the
caller holds. Declaring any column `sensitive` here SHALL need nothing beyond that `TABLE_MODIFY`: there is no
sensitivity clearance, and `TABLE_GRANT` is neither required nor sufficient. This is the same rule as on `add`
(see "Modify table schema via PATCH"): a modifier sees every column it creates, sensitive or not, because the
management surface is not filtered by read-column policies or classification.

#### Scenario: Defining a sensitive column needs the clearance

- **GIVEN** a `PENDING` table on which the entry for the caller's provider role carries `modify` only, and a caller
  holding no global privilege
- **WHEN** the caller `POST`s a schema declaring one column `sensitive: true`
- **THEN** the table is materialized with that column flagged sensitive
- **AND** `GET /v1/tables/{name}` lists that column, with `sensitive: true`, to the same caller

#### Scenario: Define and materialize a source

- **WHEN** `POST /v1/tables/{name}/schema` is called on a `PENDING` `append` source with `columns` and
  a non-empty `ordering_key` referencing declared columns
- **THEN** a single `CREATE TABLE ... ENGINE = MergeTree ORDER BY (...)` is issued, the definition
  becomes `status=ACTIVE`, and the response reflects the materialized schema

#### Scenario: Define and materialize an upsert-by-key source

- **WHEN** `POST /v1/tables/{name}/schema` is called on a `PENDING` `upsert_by_key` source with
  `columns` and a non-empty `ordering_key`
- **THEN** a single `CREATE TABLE ... ENGINE = ReplacingMergeTree(_updated_at) ORDER BY
  (ordering_key)` is issued carrying the `_updated_at` version column, and the definition becomes
  `status=ACTIVE`

#### Scenario: A source declares its scan metadata

- **WHEN** the same request also carries `identity_column` and `version_column`, each naming a column it
  declares
- **THEN** both are persisted on the definition, returned by `GET /v1/tables/{name}`, and a rule over that
  source scans it — with no migration in between

#### Scenario: A source declaring no scan metadata materializes and is not scannable

- **WHEN** `POST /v1/tables/{name}/schema` is called on a `PENDING` source with `columns` and a valid
  `ordering_key` but neither scan column — or only one of the two
- **THEN** the table materializes and becomes `ACTIVE`, `GET /v1/tables/{name}` omits whichever member was
  not declared, and a scan of a rule over that source is refused with the 400 that names the missing
  scan-metadata configuration

#### Scenario: An upsert-by-key source may declare _updated_at as its version

- **WHEN** an `upsert_by_key` source's schema request carries `version_column: "_updated_at"`
- **THEN** the value is persisted and returned by `GET /v1/tables/{name}`
- **AND** the same `version_column` on an `append` source is rejected with HTTP 422, naming the write
  discipline as the reason (it carries no `_updated_at`)

#### Scenario: A scan column the scan could not page by is rejected

- **WHEN** a source's schema request declares a `version_column` that is not a `timestamp` column, or
  either member naming a column declared `nullable: true`, or either member naming a `sensitive` column
- **THEN** the request is rejected with HTTP 422 naming the field and the property that disqualifies it, no
  ClickHouse DDL is issued, and the definition remains `PENDING`/`FAILED`

#### Scenario: A scan-metadata column absent from the declared columns is rejected

- **WHEN** `POST /v1/tables/{name}/schema` carries an `identity_column` or `version_column` naming a
  column the request does not declare
- **THEN** the request is rejected with HTTP 422 naming that column, no ClickHouse DDL is issued, and the
  definition remains `PENDING`/`FAILED`

#### Scenario: Neither scan column is accepted for an enrichment

- **WHEN** `POST /v1/tables/{name}/schema` carries an `identity_column`, or a `version_column`, for an
  `enrichment`
- **THEN** the request is rejected with HTTP 422 naming the member — the identity because the table is
  keyed on its `grain_key`, the version because the platform stamps it — and nothing is persisted

#### Scenario: Define a source with partitioning

- **WHEN** the request includes a `partition_by` naming a declared column and a time granularity
- **THEN** the rendered `CREATE TABLE` includes a matching `PARTITION BY` expression

#### Scenario: Define a source with a TTL

- **WHEN** `POST /v1/tables/{name}/schema` is called on a `PENDING` source with a valid `ttl`
  declaration `{column: "event_date", interval: 6, unit: "month"}` where `event_date` is a declared
  non-nullable `date` column
- **THEN** the rendered `CREATE TABLE` ends with `TTL event_date + INTERVAL 6 MONTH`, the catalog
  stores the TTL, and the materialized definition carries the `ttl` object

#### Scenario: Invalid TTL declaration keeps the table un-materialized

- **WHEN** `POST /v1/tables/{name}/schema` carries a `ttl` whose column is not declared, is
  nullable, or is not a `date`/`timestamp` column
- **THEN** the request is rejected with HTTP 422, no ClickHouse DDL is issued, and the definition
  remains `PENDING`/`FAILED`

#### Scenario: Define a source with an array column

- **WHEN** the request includes a column of `type=array` with `element_type: "string"`
- **THEN** the rendered `CREATE TABLE` declares that column as `Array(String)`

#### Scenario: Define and materialize an enrichment

- **WHEN** `POST /v1/tables/{name}/schema` is called on a `PENDING` enrichment with a `grain_key` that
  is a declared column of its `source_table` (and zero or more user `columns`)
- **THEN** a single `CREATE TABLE ... ENGINE = ReplacingMergeTree(_updated_at) ORDER BY (grain_key)`
  is issued carrying its grain-key and system columns plus any user columns, and the definition
  becomes `status=ACTIVE`

#### Scenario: Enrichment version column carries a default

- **WHEN** an enrichment table is materialized
- **THEN** its `_updated_at` column is rendered `DateTime64(3) DEFAULT now64(3)`, so a write that
  omits `_updated_at` still receives an increasing version stamped by ClickHouse

#### Scenario: Incomplete schema is rejected and stays pending

- **WHEN** `POST /v1/tables/{name}/schema` is called on a source with no columns or an empty
  `ordering_key`, or on an enrichment with no `grain_key`
- **THEN** the request is rejected with HTTP 422, no ClickHouse `CREATE TABLE` is issued, and the
  definition remains `status=PENDING`

#### Scenario: Inconsistent schema is rejected

- **WHEN** `POST /v1/tables/{name}/schema` declares an `ordering_key` column not present in `columns`,
  or an enrichment `grain_key` that is not a column of its `source_table`
- **THEN** the request is rejected with HTTP 422 and nothing is persisted

#### Scenario: Define on a materialized table is rejected

- **WHEN** `POST /v1/tables/{name}/schema` is called on an `ACTIVE` table
- **THEN** the request is rejected with HTTP 409 (use `PATCH` to evolve a live table)

#### Scenario: ClickHouse failure marks the table FAILED

- **WHEN** the ClickHouse `CREATE TABLE` fails during the define-and-materialize call, and the table
  does not exist on the primary afterwards
- **THEN** the system issues a best-effort `DROP TABLE IF EXISTS`, sets the definition to
  `status=FAILED`, and the response is an error using the `ErrorView` contract with no raw ClickHouse
  internals

#### Scenario: A CREATE the primary executed is kept although it reported a failure

- **GIVEN** a replica that is slow to apply DDL
- **WHEN** the `CREATE TABLE` of the define-and-materialize call reports a failure after the primary
  created the table
- **THEN** no `DROP` is issued, the definition is `status=ACTIVE`, and the lagging replica creates the
  table from the database log

#### Scenario: Schema definition with sensitive metadata needs no clearance

- **GIVEN** a `PENDING` source and a caller holding `TABLE_MODIFY` on it, with no `TABLE_GRANT` and no `TABLE_READ`
- **WHEN** the caller `POST`s a schema declaring `sensitive: true` on a column that is neither `identity_column` nor
  `version_column`
- **THEN** the schema is validated and materialized under the ordinary rules
- **AND WHEN** a schema instead declares `sensitive: true` on the column it names as `identity_column`
- **THEN** the request is rejected with HTTP 422 whatever the caller holds, and nothing is materialized

### Requirement: Table responses carry caller-effective permissions

Each table returned by `GET /v1/tables` (every list item) and `GET /v1/tables/{name}` SHALL carry a
`permissions` object with boolean `get`, `read`, `write`, `modify`, `grant`, `rows_restricted` and
`columns_restricted` fields describing what the calling identity may do with that table, computed per the
caller-effective permissions rules of
[table-access-control](../table-access-control/spec.md). All seven fields SHALL always be present
booleans (never null/absent). There is no sensitivity clearance and no list privilege, so the object SHALL carry
no `sensitive`, `read_sensitive` or `list` member; the remaining names keep their spelling. `rows_restricted`
reports whether row policies confine the caller's reads of the table, and `columns_restricted` whether the caller's
effective read-column policy excludes any catalog-exposed column of the table from its queries, through an explicit
list or a live selector, and is `false` when the caller has no read path to the table. `columns_restricted` SHALL
NOT mean that the definition omits a column: management responses list every catalog-exposed column (see "Read and
list table definitions").
`grant` reports whether the caller may manage the table's access configuration.
Mutation responses that return the table representation (create, description update, schema PATCH)
SHALL carry the same object.

#### Scenario: List items carry permissions

- **WHEN** `GET /v1/tables` is called
- **THEN** every list item carries a `permissions` object with all seven boolean fields

#### Scenario: Single get carries permissions

- **WHEN** `GET /v1/tables/{name}` is called for an existing definition
- **THEN** the response carries a `permissions` object with all seven boolean fields

#### Scenario: Create response reports the creator's permissions

- **WHEN** an authorized caller creates a table via `POST /v1/tables`
- **THEN** the 201 response reports the creator's own effective permissions on the new table — `get`,
  `read`, `write` and `modify` all `true` for a caller holding every table-scoped
  privilege, and `false` for any the caller does not hold, since `TABLE_CREATE` alone confers none of
  them; `grant` is `true` exactly when the creator holds `TABLE_GRANT` — and `rows_restricted = false` and
  `columns_restricted = false`, because a new table carries no entry

#### Scenario: No clearance or list flag is reported

- **WHEN** any table representation is returned, by a listing, a single get or a mutation response
- **THEN** its `permissions` object carries exactly `get`, `read`, `write`, `modify`, `grant`, `rows_restricted`
  and `columns_restricted`, and no `sensitive`, `read_sensitive` or `list` member

#### Scenario: Columns restricted describes the query policy, not the definition

- **GIVEN** a table with columns `a` and `b`, on which role `X`'s entry carries `get`, `read` and `columns`
  `["a"]`, and role `Z`'s entry carries `get` only
- **WHEN** a caller carrying only `X`, and then a caller carrying only `Z`, calls `GET /v1/tables/{name}`
- **THEN** both responses list `a` and `b`
- **AND** the first reports `read: true` and `columns_restricted: true`, and the second `read: false` and
  `columns_restricted: false`

### Requirement: Seeded column sensitivity on the built-in source tables

The catalog migrations SHALL seed the `sensitive` flag on the built-in tables so that columns
carrying caller identity or raw user content are classified sensitive: a `non_sensitive` read-column policy omits
them from the query surface, while an `all` selector or an explicit column list naming them admits them (see
[table-access-control](../table-access-control/spec.md), "Per-role column policies"). The classification applies by
default (see the `authentication` capability's "Sensitive column authorization" for the enforcement
rule), and management responses list these columns with their flag to every caller that may get the table.
The seeded sensitive set SHALL be `dial_usage_log_payload.jwt_claims`,
`dial_usage_log_payload.request_tags`, `dial_usage_log_payload.request_body`,
`dial_usage_log_payload.response_body`, `dial_usage_log_payload.assembled_response`,
`dial_usage_log_payload.request_cache_control`, `dial_usage_log.budget_policy`, `dial_usage_log.budget_assignment`,
and `rate_analytics.comment`. Every other seeded column SHALL default to `sensitive = false`.

`budget_policy` and `budget_assignment` SHALL be seeded sensitive because they store paths an administrator
chooses in DIAL Core's budget configuration. Nothing stops such a path from naming a user, for example a per-user
assignment at `project-a/jane.doe@example.com`, and a path that does would link `user_hash` back to a person. As
with `request_tags`, they are classified by what they can store, not by their intended role. `spending_limits_mode`,
`budget_cost_object` and `budget_outcome` SHALL stay visible: they hold a closed set of modes and outcomes, and a
cost object, which is a project id like `project_id`.

`request_cache_control` SHALL be seeded sensitive on the same grounds as `request_body`: under
`sync.request-body-mode=delta` it holds part of that body's content, the cache markers taken out of its history,
so storing a request in parts SHALL NOT relax its sensitivity.

All six SHALL carry the flag on `dial_usage_log_payload` because that is where they are stored;
re-homing them SHALL NOT relax it. `rate_analytics.comment`, `dial_usage_log.budget_policy` and
`dial_usage_log.budget_assignment` SHALL therefore be the only sensitive SOURCE columns in the seeded catalog — which
matters for any surface reporting an entity's wildcard schema, since an enrichment column is absent from one for
every caller regardless of role. Enforcement is unchanged by the move: the flag is applied
when the column enters the query model, and an enrichment column enters it under its qualified name,
so an unentitled caller sees neither spelling and a reference to either fails as an unknown field.

`dial_usage_log_payload.assembled_response` SHALL be seeded sensitive on the same grounds as the two
body columns: it stores the model's answer verbatim, which is user-visible content, and for a streamed
call it is the *only* form in which that answer can be read without reassembling a chunk transcript.
That it is a merged rather than a raw payload changes its shape, not its sensitivity.

`dial_usage_log_payload.request_tags` SHALL be seeded sensitive because it stores the producer's request
`headers` object verbatim — the ingest mapping applies no allowlist or denylist — so it may carry
credentials, cookies, forwarded client addresses, and per-user correlation identifiers. It is
classified by what it stores rather than by its intended "routing metadata" role.

`dial_usage_log.user_hash` SHALL NOT be seeded sensitive: it is a de-identified per-user surrogate
whose purpose is to let unentitled callers run per-user analytics (distinct-user counts, per-user
rollups) without exposing identity.

Sensitivity is catalog metadata, not an immutable property: a caller holding `TABLE_MODIFY` on the table MAY change
a column's flag via `PATCH /v1/tables/{name}/schema`, and the catalog row is thereafter authoritative.
Seeding is applied by a `column_mapping` update only — the flag is never part of the ClickHouse DDL, so
no seeding change materializes as an `ALTER`. The seeded tables are the exception in practice: all
three are `system`, so every modifying `/v1/tables` operation on them is refused and their seeded flags
are changed only by a further migration.

#### Scenario: Seeded sensitivity is present after migration

- **WHEN** the catalog is read after the table-catalog migrations run
- **THEN** `dial_usage_log` reports `jwt_claims` and `request_tags` with `sensitive: true` and
  `user_hash` with `sensitive: false`, `dial_usage_log_payload` reports all six of its exposed columns with
  `sensitive: true`, and `rate_analytics` reports `comment` with `sensitive: true`

#### Scenario: Budget paths are seeded sensitive

- **WHEN** the catalog is read after the migration that registers the spending-limit columns runs
- **THEN** `dial_usage_log` reports `budget_policy` and `budget_assignment` with `sensitive: true`, and
  `spending_limits_mode`, `budget_cost_object` and `budget_outcome` with `sensitive: false`
- **AND WHEN** a caller holding `TABLE_READ` with the `non_sensitive` read-column policy on `dial_usage_log` reads
  its query schema
- **THEN** `budget_policy` and `budget_assignment` are absent, and the other three are listed

#### Scenario: Management responses expose the seeded flag unfiltered

- **WHEN** a caller holding `TABLE_GET` reads `GET /v1/tables/dial_usage_log_payload`
- **THEN** the response lists `request_tags` with `sensitive: true`
- **AND WHEN** the same caller's read-column policy on `dial_usage_log` is `non_sensitive`, or it holds no
  `TABLE_READ` at all
- **THEN** the response still lists `request_tags` with `sensitive: true`

#### Scenario: A seeded sensitive column can be unrestricted by an operator

- **WHEN** a caller holding `TABLE_MODIFY` sends `PATCH /v1/tables/{name}/schema` with
  `{"update":[{"name":"<column>","sensitive":false}]}` for a **non-`system`** table whose column was
  flagged sensitive
- **THEN** the request succeeds without any ClickHouse `ALTER`, and the column is thereafter visible to
  `non_sensitive` readers on the query surface — while the same request against a seeded `system`
  table is refused with HTTP 409

#### Scenario: A non-admin caller sees no spelling of a body column

- **WHEN** a caller whose read-column policy on `dial_usage_log` is `non_sensitive` reads
  `GET /v1/queries/entities/schema/dial_usage_log` and
  then queries `"dial_usage_log_payload.request_body"`
- **THEN** the schema carries no body column, and the query is rejected as an unknown field without
  revealing that the column exists

#### Scenario: An explicit list admits a seeded sensitive column

- **GIVEN** an entry on `dial_usage_log` for role `X` carrying `read` and `columns`
  `["event_id", "dial_usage_log_payload.request_body"]`
- **WHEN** a caller carrying only `X` reads `GET /v1/queries/entities/schema/dial_usage_log` and queries
  `"dial_usage_log_payload.request_body"`
- **THEN** the schema carries that field reported `sensitive: true`, and the query returns its values

### Requirement: Heavy column metadata

Each exposed column SHALL carry a boolean `heavy` flag, default `false`, marking the column as
expensive to transfer (a large payload/blob column). Like `tag`, `display_name`, and `sensitive`, it
SHALL be **catalog-only metadata**: it SHALL NOT appear in any ClickHouse DDL, SHALL NOT be validated
against the physical column type, and changing it SHALL move no data and issue no `ALTER`.

The flag SHALL be declarable wherever column metadata is declared — a `columns` entry of
`POST /v1/tables/{name}/schema` and an `add` entry of `PATCH /v1/tables/{name}/schema` (defaulting to
`false` when omitted) — and changeable on a materialized table through the `PATCH` `update`
merge-patch. It SHALL be returned in the column payloads of `GET /v1/tables/{name}` unfiltered by
role, and preserved across a `rename`. The flag SHALL be settable on any
exposed column, including a system, grain, or ordering-key column.

`heavy` SHALL be a **cost hint, not an access control**: it SHALL NOT hide the column from any
caller and SHALL NOT restrict any clause. Its only effect is on the query surfaces' wildcard
projection (see the `structured-query` and `sql-query-translation` capabilities): a heavy column is
omitted from a wildcard expansion and returned normally when named explicitly. Confidentiality stays
governed exclusively by read-column policies and the `sensitive` classification they consult.

#### Scenario: Heavy declared at schema definition

- **WHEN** a `POST /v1/tables/{name}/schema` body declares one column with `heavy: true` and the
  others without the member
- **THEN** the table materializes with no reference to heaviness in the issued `CREATE TABLE`, and
  the catalog records `heavy: true` for that column and `false` for the rest

#### Scenario: Heavy toggled on a materialized table

- **WHEN** `PATCH /v1/tables/{name}/schema` sends `{"update": [{"name": "payload", "heavy": true}]}`
  on an `ACTIVE` table
- **THEN** the response is 200, no ClickHouse `ALTER` is issued, and `GET /v1/tables/{name}` reports
  that column with `heavy: true`

#### Scenario: Heavy is settable on a protected column

- **WHEN** an `update` entry marks an ordering-key column or a `_`-prefixed system column `heavy: true`
- **THEN** the request succeeds — the column-mutability restrictions apply to `drop`/`rename`, not to
  metadata

#### Scenario: Heavy does not restrict visibility

- **WHEN** a column is marked `heavy: true` and `sensitive: false`, and a caller holding `TABLE_READ`
  with the `non_sensitive` read-column policy
  reads the query schema and then queries that column by name
- **THEN** the column is present in the discovered schema and the query returns its values — the flag
  changes only what a wildcard expands to

### Requirement: Seeded heavy columns on the built-in source tables

The catalog migrations SHALL seed the `heavy` flag on the built-in tables' raw-payload columns
so that a wildcard projection over the seeded schema is cheap by default. The seeded heavy set SHALL
be `dial_usage_log_payload.request_body`, `dial_usage_log_payload.response_body`,
`dial_usage_log_payload.assembled_response` and `dial_usage_log_payload.request_cache_control` — the verbatim
LLM request, the verbatim response, the producer's merged response, and the cache markers a chat request's
history loses under `sync.request-body-mode=delta` (see the data-sync capability), the only seeded columns whose
per-row size is unbounded. Every other
seeded column SHALL default to `heavy = false`, including the `object`-typed
`dial_usage_log_payload.jwt_claims` and `dial_usage_log_payload.request_tags` (small claim/header
documents) and `rate_analytics.comment` (a short free-text note). `heavy` and payload ownership SHALL
remain independent: the claim/header pair lives on the enrichment without being heavy.

All four seeded heavy columns are also seeded `sensitive` (see "Seeded column sensitivity on the
built-in source tables"), so for a caller whose read-column policy on `dial_usage_log`, which governs them, is
`non_sensitive` they are already absent from the
model and the heavy flag changes nothing.

For an entitled caller the flag is now belt-and-braces on a wildcard over `dial_usage_log`: every
heavy seeded column is an enrichment column, and a wildcard never fans out into an enrichment join, so
the four are omitted whether or not they are flagged. The flag remains load-bearing where the
enrichment rule does not reach — a wildcard's expansion is still reported with `heavy` in discovery,
the `validate-sql` heavy-column warning is keyed on it, and an operator flipping it through the API
still changes what a wildcard over a non-seeded table returns.

The claim and header columns are excluded from a wildcard over `dial_usage_log` too, but by the
enrichment rule alone rather than by the heavy flag — which is what shows the two rules are
independent.

#### Scenario: Seeded heavy flags after migration

- **WHEN** the catalog is read after the table-catalog migrations run
- **THEN** `dial_usage_log_payload` reports `request_body`, `response_body`, `assembled_response` and
  `request_cache_control` with `heavy: true`, and every other column of `dial_usage_log`, `dial_usage_log_payload` and
  `rate_analytics` with `heavy: false`

#### Scenario: Management responses expose the seeded heavy flag

- **WHEN** a caller holding `TABLE_GET` reads `GET /v1/tables/dial_usage_log_payload`
- **THEN** the response lists `response_body` with `heavy: true` alongside its `sensitive: true`, so
  an operator can audit which columns a wildcard omits

#### Scenario: A wildcard omits the merged response

- **WHEN** an entitled caller runs a wildcard projection over `dial_usage_log`
- **THEN** no row carries an `assembled_response`, `request_body`, `response_body`, `jwt_claims` or
  `request_tags` key under any spelling — the last two excluded for being enrichment columns despite
  not being heavy — and naming any of them by its qualified name returns its value in full

### Requirement: Catalog reads require a table privilege

The catalog read surface SHALL be authorized per table rather than by application role.
`GET /v1/tables` SHALL return only the definitions the caller holds `TABLE_GET` on, directly or through
`TABLE_MODIFY`, held globally or granted on the table; there SHALL be no list privilege below get, and no other
privilege SHALL admit a table to the listing. `GET /v1/tables/{name}` and `GET /v1/tables/{name}/revision/{revision}`
SHALL require `TABLE_GET` on the named table, held the same way, and SHALL respond `404 not_found` when the caller
lacks it, so the listing does not disclose the existence of tables the caller may not see.

A table the caller may not get SHALL be absent from the listing rather than present-but-forbidden, and a caller
that may get no table SHALL receive `200` with no entries rather than `403`. `TABLE_READ`, held globally or
granted on a table, SHALL confer no listing, definition or revision read: it opens the query surface only (see
[query-schema-discovery](../query-schema-discovery/spec.md)), and a caller holding only it lists no table.

The read surface SHALL NOT be filtered at column granularity, as specified in "Read and list table definitions":
once the caller may get the table, a definition carries every catalog-exposed column with its `sensitive` flag,
whatever the caller's read-column policy (see [table-access-control](../table-access-control/spec.md), "Per-role
column policies"). A revision read (`GET /v1/tables/{name}/revision/{revision}`) SHALL do the same with the columns
the table had **at that revision**, each with the `sensitive` flag it carried then, neither the column policies of
that revision nor the current ones hiding any of them (see [audit-trail](../audit-trail/spec.md)).

#### Scenario: The listing is caller-filtered

- **GIVEN** two tables, one of which grants `get` to the caller's provider role
- **WHEN** a caller holding no global table privilege lists the catalog
- **THEN** the response is `200` and contains only the granted table

#### Scenario: An unreadable definition is not found

- **WHEN** that caller requests the other table by name
- **THEN** the response is `404 not_found` and does not reveal that the table exists

#### Scenario: A revision read honours the same privilege

- **WHEN** that caller requests a revision of the other table
- **THEN** the response is `404 not_found`

#### Scenario: A caller with no grants sees an empty listing

- **WHEN** a caller holding neither `TABLE_GET` nor `TABLE_MODIFY` globally, and carrying no role whose entry
  carries `get` or `modify`, lists the catalog
- **THEN** the response is `200` with no entries, also when the caller holds `TABLE_READ` globally

#### Scenario: A gettable table still shows sensitive column names

- **GIVEN** a table on which the access entry for the caller's provider role carries `get` only, and
  which has a sensitive column
- **WHEN** the caller reads that table's definition, and a revision of it at which the column was
  already sensitive
- **THEN** both responses carry the column with `sensitive: true`
- **AND WHEN** that role's entry also gains `read` with `columns` `{"selector":"non_sensitive"}`
- **THEN** both responses still carry the sensitive column

#### Scenario: A revision read hides the columns that revision's column policies hide

- **GIVEN** a table with columns `a` and `b`, on which the caller's role gained an entry carrying `get`, `read` and
  `columns` `["a"]` at revision 2, and whose entry at revision 1 carried `get` only
- **WHEN** the caller reads revision 2 and revision 1
- **THEN** both revisions carry `a` and `b`

#### Scenario: A read-only analyst gets no management view

- **GIVEN** a caller holding `TABLE_READ` globally and no `TABLE_GET` or `TABLE_MODIFY`
- **WHEN** it lists the catalog, requests a table's definition and requests a revision of it
- **THEN** the listing is `200` with no entries and both named reads are `404 not_found`
- **AND** the same caller may still discover and query that table's entity on the query surface

#### Scenario: A per-table read grant does not open the definition

- **GIVEN** a table on which the caller's provider role's entry carries `read` and `columns`
  `{"selector":"all"}`, and no `get` or `modify`
- **WHEN** a caller holding no global table privilege requests that table's definition and a revision of it
- **THEN** both responses are `404 not_found`

#### Scenario: Read does not imply management visibility

- **GIVEN** the same per-table `read` grantee
- **WHEN** it lists the catalog
- **THEN** the table is absent from the listing

#### Scenario: A modify grant lists and gets the table

- **GIVEN** a table on which the caller's provider role's entry carries `modify` only
- **WHEN** a caller holding no global table privilege lists the catalog and requests the table's definition
- **THEN** the listing contains the table, the definition is returned with every catalog-exposed column, and its
  `permissions` report `get: true`, `modify: true` and `read: false`

### Requirement: Column policies follow a rename and refuse an emptying drop

A schema change SHALL keep every stored column policy pointing at the columns it meant and SHALL never widen one. A
column policy (see [table-access-control](../table-access-control/spec.md), "Per-role column policies") is either a
live selector, `{"selector":"all"}` or `{"selector":"non_sensitive"}`, or an explicit list that names columns. A
selector names no column: every schema change SHALL leave it as stored, and it applies to the table's columns and
their classification as they stand at each request. The rules below concern explicit lists.

**Rename.** A `PATCH /v1/tables/{name}/schema` that renames a column SHALL rewrite every entry on the table whose
`columns` lists it to the new name, in the same transaction and the same audit revision as the rename. Renaming a
column of an enrichment SHALL rewrite `<enrichment>.<old>` to `<enrichment>.<new>` in the entries of its source.

**Drop.** A column dropped by `PATCH /v1/tables/{name}/schema`, a column a re-defined schema of a `PENDING` or `FAILED`
table no longer declares (`POST /v1/tables/{name}/schema`), and every column of an enrichment removed by
`DELETE /v1/tables/{enrichment}` SHALL be removed from every `columns` list that names it (as `<enrichment>.<column>`
in the source's entries for an enrichment's column). When removing them would leave any list **empty**, the request
SHALL instead be refused with HTTP 409 and machine code `column_in_column_policy`, naming the columns and the roles
whose lists they would empty, before any DDL is issued or any catalog row changes. A list SHALL never become `null`
or a selector through a schema change, because that would replace a deliberate list with the role's mapped default,
or leave an entry granting `read` without the `columns` it must carry, and SHALL never become empty, because that
is not a valid policy. Editing or removing those entries first SHALL make the operation possible. A re-defined schema
is resolved against every stored column whatever the caller's read-column policy, so a column it omits is dropped
like any other omitted column; the rules above still protect every list that names it.

**Order within one `PATCH`.** A `PATCH` that combines operations SHALL rewrite the lists in the request's canonical
order, against the lists as they stood before the request: first every `drop` prunes the dropped column's name, then
every `rename` rewrites `from` to `to` in the pruned lists. A column `add`ed in the same request is never listed by an
existing entry, even when it reuses a dropped column's name, because the drop already pruned that name. The emptying
refusal SHALL be evaluated on the lists after the prune; a rename only rewrites names a list still holds, so it never
refills a list the prune emptied, and such a request is refused.

These guarantees SHALL hold against a concurrent `PUT /v1/tables/{name}/access?role=<role>`: the refusal and the rewrite
SHALL be decided on the entries as they stand when the schema change commits, and a `PUT` committed after a rename or
drop SHALL be validated against the columns as they stand then. No interleaving SHALL leave a list empty or naming a
column the table (or, for a qualified name, the enrichment) no longer has, and none SHALL make the refusal arrive
after the `ALTER`: a schema `PATCH` SHALL hold the definition's row lock (and, for an enrichment's `PATCH` that drops
or renames a column, its source's) from
before it reads any policy until its catalog changes commit, so the entries it decides on before issuing the `ALTER`
are the entries it commits against.

These rules SHALL hold whoever the caller is, and in `none` mode too, because a policy over a missing column would
be invalid the moment it is enforced. A rename or drop that rewrites any entry SHALL increment, by one, the access
`generation` of the table whose entries it rewrites — the source's for a column of an enrichment or an enrichment's
delete, never the enrichment's — and SHALL record that generation as the last change of every role whose list it
rewrote, and of no other role (see table-access-control, "Access configuration generation"); one that rewrites none
SHALL leave every generation as it was. The refusal of a column a row policy references (see "A column a row policy
references is protected against drop and rename") SHALL be checked first, so a column referenced by both is refused
`409 column_in_row_policy`. Apart from that, `409 column_in_column_policy` SHALL be checked in no specified order
against the request's other refusals — a schema `PATCH`'s other `422` and `409` checks, a re-define's validation, and
an enrichment delete's `409` for a pipeline that reads it — so a request failing more than one of them may
receive any of their codes; every one of them is decided before any DDL is issued or any catalog row changes.

**Audit.** Every rewrite of a stored list — by a rename, a drop, a re-define or an enrichment delete — SHALL be
recorded in the revision of the operation that caused it, as an `Update` activity of the table **whose entries
changed**: the table itself for its own column, the source for an enrichment's column or an enrichment's delete. That
activity's snapshot carries the rewritten entries. A table whose entries the operation does not change records no
activity for them.

A migration that removes or renames a catalog column outside the API (in raw SQL) SHALL prune or rewrite the
`column_policies` entries that name it in the same migration, so a name left behind never re-attaches to a column
added later under it.

#### Scenario: A rename rewrites the lists that name the column

- **GIVEN** a table at access `generation` 4 on which role `X`'s entry carries `columns` `["a", "b"]`
- **WHEN** a caller holding `TABLE_MODIFY` renames `b` to `c`
- **THEN** `X`'s entry carries `["a", "c"]`, a caller carrying only `X` still sees the renamed column, and the access
  `generation` is 5

#### Scenario: Renaming an enrichment column rewrites the source's lists

- **GIVEN** a source table `usage` created through the API, with an enrichment `deployment_ref`, and an entry on
  `usage` whose `columns` names `deployment_ref.display_name`
- **WHEN** `deployment_ref`'s column `display_name` is renamed to `label`
- **THEN** the entry names `deployment_ref.label`, `usage`'s access `generation` has moved by one, and
  `deployment_ref`'s has not
- **AND** the rename's revision records an `Update` activity for `usage` whose snapshot carries the rewritten
  entry, besides the activities it records for `deployment_ref`

#### Scenario: A drop prunes a list that keeps other columns

- **GIVEN** role `X`'s entry carries `columns` `["a", "b"]`
- **WHEN** a caller holding `TABLE_MODIFY` drops `b`
- **THEN** the drop is applied and `X`'s entry carries `["a"]`

#### Scenario: Dropping a column and adding a new one under its name in one PATCH

- **GIVEN** role `X`'s entry carries `columns` `["a", "c"]`
- **WHEN** a caller holding `TABLE_MODIFY` sends one `PATCH` that drops `c` and adds a new column `c`
- **THEN** the request is applied and `X`'s entry carries `["a"]`, so a caller carrying only `X` does not see the new
  `c`

#### Scenario: Dropping a column and renaming another to its name in one PATCH

- **GIVEN** role `X`'s entry carries `columns` `["a", "b", "c"]`
- **WHEN** a caller holding `TABLE_MODIFY` sends one `PATCH` that drops `c` and renames `b` to `c`
- **THEN** the request is applied and `X`'s entry carries `["a", "c"]`, where `c` is the renamed `b`

#### Scenario: A drop that would empty a list is refused

- **GIVEN** role `X`'s entry carries `columns` `["b"]`
- **WHEN** a caller drops `b`
- **THEN** the request is refused `409 column_in_column_policy` naming `b` and `X`, no `ALTER` is issued, and `X`'s
  entry is unchanged

#### Scenario: Deleting an enrichment that a list depends on is refused

- **GIVEN** an entry on a source whose `columns` names only columns of its enrichment `e`
- **WHEN** a caller deletes `e`
- **THEN** the request is refused `409 column_in_column_policy` and `e` is not dropped
- **AND WHEN** the list also names a column of the source
- **THEN** `e` is deleted and the list keeps only the source's column

#### Scenario: Re-defining a failed table without a listed column

- **GIVEN** a `FAILED` table with columns `a` and `b` and an entry whose `columns` is `["b"]`
- **WHEN** a caller posts the table's schema again without `b`
- **THEN** the request is refused `409 column_in_column_policy`, the stored columns are unchanged, and no `CREATE` is
  issued

#### Scenario: A column referenced by a row policy and a column policy

- **GIVEN** column `project_id`, referenced by role `X`'s row policy and listed alone in role `Y`'s `columns`
- **WHEN** a caller drops `project_id`
- **THEN** the request is refused `409 column_in_row_policy`

#### Scenario: A schema change that touches no list leaves the generation

- **GIVEN** a table at access `generation` 2 whose entries list only `a`
- **WHEN** column `z` is dropped
- **THEN** the access `generation` is still 2

#### Scenario: A drop racing an access PUT never empties a list

- **GIVEN** role `Y` has no entry, and a table has columns `a` and `b`
- **WHEN** a `PUT` storing `columns` `["b"]` for `Y` and a `PATCH` dropping `b` run concurrently
- **THEN** either the `PUT` commits first and the drop is refused `409 column_in_column_policy`, or the drop commits
  first and the `PUT` is refused `422 validation_error` naming `b`; `Y` never holds `[]` or a list naming `b` once `b`
  is gone

#### Scenario: A selector is left as stored by a rename and a drop

- **GIVEN** a table at access `generation` 3 with columns `a` and `b`, whose only entry, for role `X`, carries `read`
  and `columns` `{"selector":"non_sensitive"}`
- **WHEN** a caller holding `TABLE_MODIFY` renames `b` to `c`, and later drops `c`
- **THEN** both requests are applied, neither is refused `409 column_in_column_policy`, `X`'s entry still carries
  `{"selector":"non_sensitive"}`, and the access `generation` is still 3
