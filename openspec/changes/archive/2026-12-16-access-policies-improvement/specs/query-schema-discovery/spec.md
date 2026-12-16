## MODIFIED Requirements

### Requirement: Queryable entity catalog

The system SHALL expose, at `GET /v1/queries/entities`, the list of entities that can be named as the
`entity` of a structured query. Queryable entities SHALL be derived from the table-management catalog:
each `ACTIVE` `source` table is one queryable entity, of either write discipline — an `upsert_by_key`
source (a rollup target) is listed exactly like an `append` source, with no separate table kind for
aggregation. Enrichment tables SHALL
NOT be listed as queryable entities — enrichments are surfaced only as flattened columns on their
source (see the base-schema requirement). Each catalog item SHALL carry the entity wire `name` and a
boolean `supports_final`: `true` when the entity is final-capable — its source is `upsert_by_key`, or it has
an active enrichment the caller may read (`TABLE_READ`, the bar execution resolves the entity at and the
listing itself filters at, see "Discovery is authorized per entity"; an enrichment's read is its source's, see
[table-access-control](../table-access-control/spec.md), so a caller that may read the source may read each of its
active enrichments) — and `false` otherwise, so a caller can tell where a structured
query's `"final": true` and a SQL `FINAL` are legal and where they are rejected with `illegal_final` (see
[structured-query](../structured-query/spec.md) "Read result deduplication"). `supports_final` is also what
an absent `final` resolves to. It SHALL NOT reveal an enrichment the caller cannot read, and an enrichment
the caller may get but not read SHALL NOT make it `true`.
Entities SHALL be listed in stable alphabetical order by name.

#### Scenario: Catalog lists queryable source entities

- **WHEN** `GET /v1/queries/entities` is called
- **THEN** the response lists each materialized `source` table as a queryable entity in alphabetical
  order, including `dial_usage_log`, and does not list enrichment tables

#### Scenario: An upsert-by-key source is listed

- **WHEN** an `upsert_by_key` source is materialized and `GET /v1/queries/entities` is called
- **THEN** it appears in the list in alphabetical order alongside the `append` sources, and
  `GET /v1/queries/entities/schema/{name}` returns its flat schema

#### Scenario: Catalog items report whether FINAL is supported

- **WHEN** `GET /v1/queries/entities` is called with `dial_usage_log` (`upsert_by_key`), an `append` source
  with no enrichment, and an `append` source with an enrichment materialized
- **THEN** the `dial_usage_log` item and the enriched `append` source's item carry `"supports_final": true`,
  and the unenriched `append` source's item carries `"supports_final": false`

#### Scenario: An enrichment the caller cannot read does not make the entity final-capable

- **WHEN** a caller holds `get` but not `read` on an `append` source whose only enrichment is active, and
  so may not read that enrichment either, and calls `GET /v1/queries/entities`
- **THEN** the listing carries no item for that source, so nothing reports it final-capable, matching translation,
  where the same caller's query over it is refused as naming an unknown entity

#### Scenario: A reader of the source makes an enriched append source final-capable

- **WHEN** a caller holding `read` on an `append` source and nothing on its active enrichment calls
  `GET /v1/queries/entities`
- **THEN** that source's item carries `"supports_final": true`

### Requirement: Instance-independent base schema

The system SHALL expose, at `GET /v1/queries/entities/schema/{name}`, the entity's flat schema sourced
from the table-management catalog. The flat schema SHALL be the union of the source table's exposed
columns and every attached enrichment's exposed columns; foreign-key (join) columns SHALL be hidden
and SHALL NOT appear. The source's columns SHALL be exposed under their bare exposed `name`, while each
enrichment column SHALL be exposed under a table-qualified flat name `<enrichment_table>.<name>` (dot
separator) so that a source column and an enrichment column — or two enrichments — may share the same
bare `name` without colliding. Because table and column names match `^[a-z][a-z0-9_]*$` (no dot),
qualified names are unambiguous and unique by construction. Each field SHALL carry its flat `name` (bare
for source columns, qualified for enrichment columns), its flat field type, for an `array`-typed field
its `element_type` (absent/null for non-array fields), the bare physical `source`
column it maps to, the column's optional user-friendly `display_name` (null when unset), the column's
optional identifying `tag` (null when unset), the column's `sensitive` flag (default false), and the
column's `heavy` flag (default false).

The `heavy` flag SHALL tell the client which fields a **wildcard** projection omits — an omitted
row-mode `select` on `POST /v1/queries/execute`, or a SQL `SELECT *` — so the cost of the default
"give me everything" query is discoverable before it is issued (see the `structured-query` capability's
"Wildcard projection excludes heavy columns"). Unlike `sensitive`, `heavy` SHALL NOT be role-filtered
and SHALL NOT hide the field: it is a transfer-cost hint, so the field is returned to every caller who
may see it, carrying the flag, and stays selectable by name.

The returned schema SHALL be filtered per owning table by the caller's effective read-column policy (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role"): a field whose column
that policy does not admit, or a computed field over such a column, SHALL be omitted from the response entirely
(hidden, not merely flagged), so the caller cannot tell an excluded field from a non-existent one. The fields
returned SHALL be exactly the ones execution resolves for the same caller. Sensitivity is a classification, not a
separate gate: a `sensitive` field is omitted exactly when the policy excludes its column, as the `non_sensitive`
selector does, and is returned carrying `sensitive: true` when the policy admits it, through the `all` selector or an
explicit list naming it, with no further clearance. A selector SHALL be judged on each owning column's current
classification, so marking or unmarking a column, or changing a policy, changes the schema from the next request.
All fields SHALL be returned, each carrying its `sensitive` flag so a client can see which columns are
classified sensitive, only to a caller whose policies exclude no column of
the entity, and to every caller when security is disabled (`security.mode=none`).

#### Scenario: A field hidden by a column policy is omitted for an entitled caller

- **GIVEN** a caller whose only governing role on `dial_usage_log` carries `read` and `columns`
  `["model", "project_id"]`
- **WHEN** it calls `GET /v1/queries/entities/schema/dial_usage_log`
- **THEN** the response lists `model` and `project_id` and no other field of the source or of its
  enrichments, exactly as if the omitted columns did not exist

#### Scenario: Base schema lists the entity's flat fields

- **WHEN** `GET /v1/queries/entities/schema/dial_usage_log` is called
- **THEN** the response lists the entity's fields with their mapped types — e.g. `project_id` typed
  `string`, `total_tokens` typed `long`, `request_time` typed `timestamp`, and `execution_path` typed
  `array`

#### Scenario: Array fields carry their element type

- **WHEN** `GET /v1/queries/entities/schema/{source}` is called for an entity with an `array`-typed
  column (e.g. `dial_usage_log.execution_path`)
- **THEN** the corresponding flat field carries `type: "array"` and its `element_type` (e.g.
  `"string"`), while non-array fields carry a null/absent `element_type`

#### Scenario: Flat fields carry their column display name

- **WHEN** a source (or one of its enrichments) has a column with a `display_name` and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the corresponding flat field carries that `display_name`, while fields whose columns have no
  display name carry a null `display_name`

#### Scenario: Flat fields carry their column tag

- **WHEN** a source (or one of its enrichments) has a column with an identifying `tag` and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the corresponding flat field carries that `tag`, while fields whose columns have no tag carry
  a null `tag`

#### Scenario: Sensitive fields are hidden from non-admin callers

- **WHEN** a caller whose read-column policy on the owning table is the `non_sensitive` selector, such as one
  mapped to `READ_ONLY_ANALYTIC`, calls
  `GET /v1/queries/entities/schema/{source}` for an
  entity that has one or more sensitive columns
- **THEN** the sensitive fields are absent from the returned field list, while all non-sensitive fields
  are present

#### Scenario: Sensitive fields are visible to FULL_ADMIN and carry the flag

- **WHEN** a caller whose read-column policy on the owning table is the `all` selector, such as one mapped to
  `FULL_ADMIN` (or any caller when
  `security.mode=none`), calls
  `GET /v1/queries/entities/schema/{source}`
- **THEN** the response includes the sensitive fields, each carrying `sensitive: true`, and
  non-sensitive fields carry `sensitive: false`

#### Scenario: An explicit list admits a sensitive field without a clearance

- **GIVEN** a caller whose only governing role on `dial_usage_log` carries `read` and `columns`
  `["project_id", "dial_usage_log_payload.request_body"]`, `request_body` being classified `sensitive`
- **WHEN** it calls `GET /v1/queries/entities/schema/dial_usage_log`
- **THEN** the response lists `project_id` and `dial_usage_log_payload.request_body`, the latter carrying
  `sensitive: true`, and no other field

#### Scenario: Reclassifying a column changes the schema on the next request

- **GIVEN** a caller whose read-column policy on a source is the `non_sensitive` selector, and a non-sensitive column
  `region` of that source
- **WHEN** a schema patch marks `region` `sensitive` and the caller then reads the entity's schema
- **THEN** `region` is absent
- **AND WHEN** a later patch clears the flag and the caller reads the schema again
- **THEN** `region` is listed, carrying `sensitive: false`

#### Scenario: Flat fields carry their column heavy flag

- **WHEN** a source (or one of its enrichments) has a column marked `heavy` and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the corresponding flat field carries `heavy: true`, while every other field carries
  `heavy: false`

#### Scenario: Heavy fields are visible to non-admin callers

- **WHEN** a caller whose read-column policy on the owning table is the `non_sensitive` selector calls
  `GET /v1/queries/entities/schema/{source}` for an entity with a non-sensitive `heavy` column
- **THEN** the field is present in the response with `heavy: true` — heaviness never hides a field —
  and the caller may select it by name

#### Scenario: Enrichment columns are flattened into the source schema

- **WHEN** a source has one or more attached enrichments and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the response lists the source's exposed columns under their bare `name` plus every
  enrichment's exposed columns under their table-qualified flat name `<enrichment_table>.<name>` as a
  single flat field list, excluding the enrichment foreign-key columns, and each enrichment field's
  `source` is the bare physical column name

#### Scenario: Two enrichments exposing the same column name are both surfaced

- **WHEN** a source has two enrichments that each expose a column with the same bare `name` and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the response lists both as distinct qualified flat fields (`<enrichment_a>.<name>` and
  `<enrichment_b>.<name>`) rather than rejecting the second enrichment

### Requirement: Tag-ordered field sorting

When the source table has a tag ordering set, the system SHALL return the base-schema `fields`
array already sorted by tag group: fields whose `tag` appears in `tag_order` come first, grouped
in `tag_order` list order; fields whose `tag` is not listed come next, their groups ordered
alphabetically by tag name; untagged fields (null `tag`) come last. Within each group — including
the untagged group — fields SHALL be sorted alphabetically by their flat `name` (bare or
table-qualified). The sort SHALL be applied after read-column policy filtering and SHALL
only change field order, never field content or presence.

When the source table has no tag ordering set (`tag_order` is `null`), the `fields` order SHALL
remain the pre-existing behavior — the source's columns in column-ordinal order followed by
enrichment fields — unchanged, so tables without an ordering behave exactly as before this
capability existed.

#### Scenario: Fields are grouped and sorted per the tag order

- **WHEN** a source has `tag_order: ["identifier", "cost"]` and columns tagged `cost`,
  `identifier`, and `token-usage` (unlisted), plus an untagged column, and
  `GET /v1/queries/entities/schema/{source}` is called
- **THEN** the response lists all `identifier` fields first, then all `cost` fields, then the
  `token-usage` fields, then the untagged fields — each group sorted alphabetically by flat
  field `name`

#### Scenario: Unlisted tag groups follow listed groups alphabetically

- **WHEN** a source's ordering lists none of `beta` and `alpha`, both of which appear as tags on
  its columns alongside listed tags, and the schema is fetched
- **THEN** the `alpha` group precedes the `beta` group, and both come after every listed-tag
  group and before the untagged fields

#### Scenario: New tag from churn lands after ordered groups without breaking

- **WHEN** a column is added with (or retagged to) a brand-new tag not present in the table's
  `tag_order`, and the schema is fetched
- **THEN** the new tag's fields appear grouped after the listed-tag groups (alphabetically among
  unlisted tags) and before untagged fields, with no error and no change to the stored ordering

#### Scenario: Without an ordering the field order is unchanged

- **WHEN** `GET /v1/queries/entities/schema/{source}` is called for a source with no tag ordering
- **THEN** the `fields` array is in the pre-existing column-ordinal order (enrichment fields
  appended), byte-for-byte as before this capability

### Requirement: Enum fields carry their declared domain

`GET /v1/queries/entities/schema/{name}` SHALL list a flat field backed by a catalog column of type
`enum` (see [table-management](../table-management/spec.md), "Enum column type") with
`type: "enum"`, and SHALL carry that column's declared domain as `enum_values` — a JSON array of
strings in declared order. A field backed by a column of any other type SHALL carry an absent or
null `enum_values`.

Publishing the domain is the point of the type on this surface: it lets a consumer build a value
picker or validate a filter from discovery alone, rather than sampling the data with a
`SELECT DISTINCT`.

`enum_values` SHALL follow the same visibility rules as the rest of a field's metadata: a field
hidden from the caller — a column its effective read-column policy does not admit, a `sensitive` column
under the `non_sensitive` selector included (see [table-access-control](../table-access-control/spec.md), "Hidden
columns are absent from every query surface") — does not appear at all, and therefore neither does its
domain.

#### Scenario: Enum field lists its domain

- **WHEN** a table has an `enum` column `status` declaring `enum_values: ["pending", "running"]`
  and the caller requests that entity's schema
- **THEN** the corresponding flat field carries `type: "enum"` and
  `enum_values: ["pending", "running"]` in that order

#### Scenario: Non-enum field carries no domain

- **WHEN** the entity's schema is requested for a `string` column
- **THEN** that field carries `type: "string"` and a null or absent `enum_values`

#### Scenario: A hidden sensitive enum column exposes no domain

- **WHEN** a caller whose read-column policy on the owning table is the `non_sensitive` selector requests the
  schema of an entity holding a `sensitive` `enum`
  column
- **THEN** the field is absent from the response entirely, along with its domain

### Requirement: Discovery is authorized per entity

`GET /v1/queries/entities` SHALL list only entities whose active source the caller holds `TABLE_READ` on, held
globally or granted on the source; a caller that may read none receives an empty list.
`GET /v1/queries/entities/schema/{name}` SHALL require `TABLE_READ` on the entity's source and SHALL respond
`404 not_found` when the caller lacks it, exactly as for an entity that does not exist. `TABLE_GET` alone, held
globally, granted, or implied by `TABLE_MODIFY`, SHALL open neither: it authorizes the table-management surface, and
`TABLE_GET` and `TABLE_READ` imply each other in neither direction (see [authentication](../authentication/spec.md)).

`GET /v1/queries/functions` and `GET /v1/queries/sql-functions` SHALL require authentication only:
they describe the query languages and carry no tenant data.

Where an entity is listed, its schema SHALL contain exactly the fields that caller may reference: those its effective
read-column policies admit (see [table-access-control](../table-access-control/spec.md), "Column visibility by caller
role"), with enrichments' columns selected through the source's policy and a computed field present only when every
column it returns is admitted (see `structured-query`). A change to a policy, or to a column's classification that a
selector reads, SHALL apply from the next request.

Query metadata belongs to the query family: entity names and fields describe what a caller may query, so discovery
resolves at the bar execution uses. The listing, the schema read, translation, SQL validation and execution SHALL all
resolve at `TABLE_READ` with the same columns, as the Flight surface's `GetTables` and column metadata do (see
`flight-sql-endpoint`), so a name discovery advertises is one a query may name, and a field it lists is one a query may
reference. Discovery does not promise that a query passes the checks that are not authorization, such as field types,
the function catalog or the query budget.

#### Scenario: A TABLE_LIST-only caller sees the name and not the schema

- **GIVEN** a caller holding `TABLE_GET` globally and no `TABLE_READ`, there being no list privilege to hold alone
- **WHEN** the caller lists entities and then requests an entity's schema
- **THEN** the listing is empty and the schema read is `404 not_found`

#### Scenario: A management grant opens no query metadata

- **GIVEN** a source on which the caller's provider role's entry carries `privileges` `["modify"]`, the caller holding
  no global privilege
- **WHEN** the caller lists entities and requests that entity's schema
- **THEN** the listing does not carry the entity and the schema read is `404 not_found`, while
  `GET /v1/tables/{name}` returns the table's definition

#### Scenario: The entity list is caller-filtered

- **GIVEN** two sources, one of which grants the caller's provider role `read` and the other only `get`
- **WHEN** a caller holding no global read privilege lists entities
- **THEN** the response contains only the readable entity

#### Scenario: Schema fields are the fields execution resolves

- **GIVEN** a caller whose only governing role on a source carries `read` and `columns` `["model", "project_id"]`
- **WHEN** it reads the entity's schema and posts `SELECT *` over it to `/v1/queries/execute-sql`
- **THEN** the schema lists `model` and `project_id` only, and the rows carry those two keys only

#### Scenario: An unreadable entity's schema is not found

- **WHEN** that caller requests the other entity's schema
- **THEN** the response is `404 not_found` and does not reveal that the entity exists

#### Scenario: The function catalog needs no table privilege

- **WHEN** an authenticated caller holding no table privilege requests the function catalog
- **THEN** the response is `200` with the supported functions

#### Scenario: The SQL function catalog needs no table privilege

- **WHEN** an authenticated caller holding no table privilege requests `GET /v1/queries/sql-functions`
- **THEN** the response is `200` with the SQL function catalog

### Requirement: Discovery flags projection-only fields

Every field of `GET /v1/queries/entities/schema/{name}` SHALL carry a boolean `projection_only`. It SHALL be `true`
for a computed field — `dial_usage_log_payload.request_body_full` and `dial_usage_log_payload.request_body_rebuild`
(see the table-management capability, "Seeded payload enrichment on dial_usage_log") — and `false` for every field
backed by a catalog column. A `projection_only` field's `source` SHALL be its own bare name, since no physical column
backs it. The flag SHALL NOT be role-filtered: a field is listed or hidden by the caller's read-column policy, and
a listed field always carries its flag.

The SQL `INFORMATION_SCHEMA.COLUMNS` view SHALL list a computed field like any other column of its entity, under the
same visibility rule, and SHALL NOT add a column for the flag.

#### Scenario: The rebuilt body is flagged projection-only

- **WHEN** an entitled caller reads `GET /v1/queries/entities/schema/dial_usage_log`
- **THEN** `dial_usage_log_payload.request_body_full` and `dial_usage_log_payload.request_body_rebuild` carry
  `projection_only: true`, and `dial_usage_log_payload.request_body` and `request_time` carry
  `projection_only: false`

#### Scenario: Every field carries the flag

- **WHEN** any entity schema is read
- **THEN** every field object carries `projection_only`, `false` unless the field is computed

