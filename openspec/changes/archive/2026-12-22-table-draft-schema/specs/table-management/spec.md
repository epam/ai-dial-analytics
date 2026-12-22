# Spec Delta

## ADDED Requirements

### Requirement: Save a draft table schema

The system SHALL expose `PUT /v1/tables/{name}/schema` to save the schema of a `PENDING` or `FAILED` table without
materializing it. The body SHALL be that of `POST /v1/tables/{name}/schema`, and SHALL replace the stored columns, keys,
`ttl` and scan members as a whole: a member it omits is cleared. The call SHALL issue no ClickHouse DDL, SHALL leave
`status` unchanged, and SHALL return 200 with the table. On an `ACTIVE` table it SHALL be 409 `conflict`.

#### Scenario: A source draft is saved and read back

- **GIVEN** a `PENDING` source
- **WHEN** `PUT /v1/tables/{name}/schema` declares two columns and an `ordering_key` naming one of them
- **THEN** the response is 200 with `status: "pending"`, `GET /v1/tables/{name}` returns those columns and the
  `ordering_key`, the table's list item carries `column_count: 2`, and no table of that name exists in ClickHouse

#### Scenario: A second save replaces the first

- **GIVEN** a `PENDING` source whose draft declares columns `a` and `b`, an `ordering_key`, a `partition_by`, a `ttl`,
  an `identity_column` and a `version_column`
- **WHEN** `PUT /v1/tables/{name}/schema` declares only column `a`, with another type
- **THEN** `GET /v1/tables/{name}` returns `a` alone with its new type, an empty `ordering_key`, and none of the other
  members

#### Scenario: An enrichment draft reads back as sent

- **WHEN** `PUT /v1/tables/{name}/schema` on a `PENDING` enrichment declares a `grain_key` and one column
- **THEN** `GET /v1/tables/{name}` returns that column alone, without the provenance columns
- **AND WHEN** the same body is sent to `POST /v1/tables/{name}/schema`
- **THEN** the table is `ACTIVE` and the provenance columns are added after it

#### Scenario: A draft can be corrected after a failed publish

- **GIVEN** a table that is `FAILED` because its `CREATE TABLE` failed
- **WHEN** `PUT /v1/tables/{name}/schema` saves a changed schema
- **THEN** the response is 200 with `status: "failed"`, and a later `POST /v1/tables/{name}/schema` can publish it

#### Scenario: A materialized table takes no draft

- **WHEN** `PUT /v1/tables/{name}/schema` is called on an `ACTIVE` table, or waits for a publish that makes it `ACTIVE`
- **THEN** the response is 409 `conflict` and the table's columns are unchanged

#### Scenario: Unknown and system tables take no draft

- **WHEN** a caller holding `TABLE_MODIFY` globally calls `PUT /v1/tables/{name}/schema` for a name not in the catalog
- **THEN** the response is 404 `not_found`
- **AND WHEN** it is called for a `system` table
- **THEN** the response is 409 with the system-owned error code, and nothing changes

#### Scenario: A draft table stays out of queries and row writes

- **GIVEN** a `PENDING` source with a saved draft, and a `PENDING` enrichment of an `ACTIVE` source with a saved draft
- **WHEN** a caller lists queryable entities, reads the `ACTIVE` source's query schema, and writes rows to the draft
  source
- **THEN** neither draft contributes an entity or a field, and the row write is 409

### Requirement: A draft schema may be incomplete but not invalid

A draft save SHALL accept a schema that is incomplete for the table's kind: a source with no `columns` or no
`ordering_key`, an enrichment with no `grain_key`. Everything the body does declare SHALL meet the rules
`POST /v1/tables/{name}/schema` applies to it (see "Schema validation", "Table TTL" and "Catalog limits"); otherwise the
request SHALL be refused with 422 `validation_error` and the stored draft SHALL stay as it was.

#### Scenario: Incomplete drafts are accepted

- **WHEN** `PUT /v1/tables/{name}/schema` is sent for a source with columns and no `ordering_key`, for a source with an
  empty body `{}`, and for an enrichment with columns and no `grain_key`
- **THEN** each response is 200
- **AND WHEN** the same bodies are sent to `POST /v1/tables/{name}/schema`
- **THEN** each response is 422 `validation_error`, and the saved drafts are unchanged

#### Scenario: A key naming an undeclared column is refused

- **GIVEN** a `PENDING` source with a saved draft
- **WHEN** `PUT /v1/tables/{name}/schema` carries an `ordering_key`, `partition_by`, `ttl`, `identity_column` or
  `version_column` naming a column the body does not declare
- **THEN** the response is 422 `validation_error` naming the column, and the saved draft is unchanged

#### Scenario: Invalid columns are refused

- **WHEN** `PUT /v1/tables/{name}/schema` declares two columns with one `name`, a column whose name is not snake_case, or
  more columns than the catalog limit
- **THEN** the response is 422 `validation_error`, and the saved draft is unchanged

#### Scenario: Members the table's kind does not take are refused

- **WHEN** `PUT /v1/tables/{name}/schema` carries an `identity_column` or a `partition_by` for an enrichment, or a `write`
  member for any table
- **THEN** the response is 422 `validation_error`

#### Scenario: A draft is judged against its source as it is now

- **GIVEN** a `PENDING` enrichment whose saved draft is keyed on source column `region_id`
- **WHEN** `region_id` is dropped from the source and the same draft is saved or published again
- **THEN** the response is 422 `validation_error` naming `region_id`

### Requirement: A draft save follows the rules of a schema definition

A draft save SHALL require `TABLE_MODIFY` on the table, globally or by grant, and `TABLE_SENSITIVE` as well to declare a
`sensitive` column. The row-policy and column-policy guards and the audit records of a re-definition through
`POST /v1/tables/{name}/schema` SHALL apply to it unchanged, and so SHALL the rule that an omitted column is dropped even
when the caller cannot see it.

#### Scenario: A modify grant authorizes a draft save

- **GIVEN** a `PENDING` table whose `modify` list contains the caller's provider role
- **WHEN** the caller, holding no global privilege, saves a draft
- **THEN** the response is 200
- **AND WHEN** a caller who can read the table but holds no `modify` on it saves a draft
- **THEN** the response is 403 `forbidden`

#### Scenario: Declaring a sensitive column in a draft needs the clearance

- **WHEN** a caller holding `modify` but not `TABLE_SENSITIVE` on a `PENDING` table saves a draft with a column declared
  `sensitive: true`
- **THEN** the response is 403 `forbidden`, and the saved draft is unchanged

#### Scenario: A column hidden from the caller is dropped when omitted

- **GIVEN** a `PENDING` table whose draft has a column `a` and a sensitive column `s`
- **WHEN** a caller holding `modify` but not `TABLE_SENSITIVE` saves a draft declaring `a` only
- **THEN** the response is 200, and a caller holding the clearance reads back `a` only

#### Scenario: A draft cannot drop a column a policy needs

- **GIVEN** a `PENDING` table whose draft has columns `region` and `amount`
- **WHEN** a draft without `region` is saved while a row policy on the table filters on `region`
- **THEN** the response is 409 `column_in_row_policy`, and the saved draft is unchanged
- **AND WHEN** instead a role's `columns` list holds `region` alone
- **THEN** the response is 409 `column_in_column_policy`

#### Scenario: A draft save is audited

- **WHEN** a draft that adds one column to a stored one is saved
- **THEN** one revision records a `Create` for the added column and an `Update` for the re-stated one, attributed to the
  caller

## MODIFIED Requirements

### Requirement: Table definition catalog

The system SHALL maintain a Postgres-backed catalog of table definitions, each carrying a `name`
(the catalog key, equal to the ClickHouse table name), a `description`, a `type` ∈ {`source`,
`enrichment`}, a `write` discipline ∈ {`append`, `upsert_by_key`} (see "Table write discipline"), and
a `status` ∈ {`PENDING`, `ACTIVE`, `FAILED`} (a create records the
definition as `PENDING` — identity recorded, **not yet materialized** in ClickHouse; the table is
materialized by an explicit `POST /v1/tables/{name}/schema` that defines its physical schema, issues
`CREATE TABLE`, and flips it to `ACTIVE`, or records `FAILED` on a materialization error; `PENDING` is
a durable "identity recorded, not materialized" state, and only an `ACTIVE` definition is queryable or
writable). `FAILED` SHALL be produced only by a failed materialization and SHALL NOT be entered from
`ACTIVE`; `PENDING` and `FAILED` are the un-materialized states (no confirmed ClickHouse table) and —
because row writes require `ACTIVE` — a `FAILED` table holds no user data, making it safe to re-define
its schema (retry). The definition also carries a `system` boolean flag
(default `false`) marking the definition as owned/managed by ADAS and therefore not modifiable through
the API (see "System-owned table protection"). A `source` definition SHALL additionally carry an
optional `ordering_key` and an optional `partition_by`; an `enrichment` definition SHALL additionally
carry the `source_table` it enriches (required at create and immutable), and an optional `grain_key`
and `cardinality`. The physical-schema fields (`columns`, and a source's `ordering_key`/`partition_by`
or an enrichment's `grain_key`/`cardinality`) MAY be unset on a `PENDING` definition and are populated
through the schema resource: saved as a draft by `PUT /v1/tables/{name}/schema`, or defined and
materialized by `POST /v1/tables/{name}/schema`. A table addressed in the API path
`/v1/tables/{table_id}` SHALL be identified by its `name`. The catalog SHALL be the source of truth for
which tables exist and how their columns are exposed; it SHALL replace the hardcoded
`DialUsageLogSchema` and the throwaway `metadata` table.

#### Scenario: dial_usage_log is present after migration

- **WHEN** the catalog is read after the table-catalog migration runs
- **THEN** it contains `dial_usage_log` as a `source` with `status=ACTIVE`, `write=append`, and its
  column mapping (the backfilled row carries its reserved `_`-prefixed system columns and its `array`
  column `execution_path` with element type `string`), and the previous `metadata` table and
  `/v1/metadata` endpoints no longer exist

### Requirement: System-owned table protection

The system SHALL support a table-level `system` boolean flag on each table definition marking it as
owned and managed by ADAS itself (materialized out of band and, for the seeded tables, populated by
the `data-sync` ingest job writing directly to ClickHouse). The flag SHALL be server-controlled
catalog metadata: it SHALL be set only by database migration, SHALL default to `false` for every
definition, and SHALL NOT be settable, clearable, or otherwise mutable through any `/v1/tables`
request. `POST /v1/tables` SHALL ignore any client-supplied `system` value and always persist a
newly created table as `system=false`; no `/v1/tables` update or schema operation SHALL ever change
`system`. "Ignore" SHALL mean *accepted and not honoured*, not *refused*: the flag is echoed by every
table read, so a caller creating a table from one it read back sends it without choosing to, and a
request body that declines fields it does not declare would otherwise reject that body over a value the
server was always going to overwrite. The three seeded tables — the sources `dial_usage_log` and
`rate_analytics`, and the enrichment `dial_usage_log_payload` — SHALL be `system=true` after migration.
The flag is a table facet independent of `type`: it says who owns the definition, not what the
definition is, so a seeded enrichment is protected on exactly the same terms as a seeded source.

A `system` table SHALL be fully readable, listable, and queryable, but SHALL reject every modifying
`/v1/tables` operation — `PUT /v1/tables/{name}` (description/tag_order), `PUT /v1/tables/{name}/schema`
(draft save), `POST /v1/tables/{name}/schema` (define + materialize), `PATCH /v1/tables/{name}/schema`, `DELETE /v1/tables/{name}`, and
`POST /v1/tables/{name}/rows` — with HTTP 409 and the shared
`ErrorView` contract using a stable `error` code identifying the table as system-owned, without
performing the operation or issuing any ClickHouse DDL or write. The check SHALL apply regardless of
what the caller holds: a caller holding every privilege is refused just as any other caller is. Grant
lists on a `system` table are restricted by **key** rather than refused wholesale — the read-side keys
are storable, `write` and `modify` must stay empty — because the read side is not a modifying operation
(see `table-access-control`).

#### Scenario: Seeded tables are system after migration

- **WHEN** the catalog is read after the system-table-flag migration runs
- **THEN** `dial_usage_log`, `rate_analytics` and `dial_usage_log_payload` carry `system=true`, and
  every other definition carries `system=false`

#### Scenario: Create never sets system

- **WHEN** `POST /v1/tables` is called, including with a body that attempts to supply `system=true`
- **THEN** the created definition is persisted with `system=false`

#### Scenario: Update of a system table is rejected

- **WHEN** `PUT /v1/tables/{name}` is called for a `system` table
- **THEN** the request is rejected with HTTP 409 using the `ErrorView` contract with the
  system-owned `error` code, and nothing is changed

#### Scenario: Defining the schema of a system table is rejected

- **WHEN** `POST /v1/tables/{name}/schema` is called for a `system` table
- **THEN** the request is rejected with HTTP 409, and no schema is stored and no ClickHouse DDL is issued

#### Scenario: Schema PATCH of a system table is rejected

- **WHEN** `PATCH /v1/tables/{name}/schema` is called for a `system` table
- **THEN** the request is rejected with HTTP 409, no ClickHouse `ALTER` is issued, and the column
  mapping is unchanged

#### Scenario: Delete of a system table is rejected

- **WHEN** `DELETE /v1/tables/{name}` is called for a `system` table
- **THEN** the request is rejected with HTTP 409, no `DROP TABLE` is issued, and the catalog rows
  remain

#### Scenario: Row write to a system table is rejected

- **WHEN** `POST /v1/tables/{name}/rows` is called for a `system` table
- **THEN** the request is rejected with HTTP 409, no rows are inserted, and no ClickHouse write is
  issued

#### Scenario: System table stays readable and queryable

- **WHEN** `GET /v1/tables/{name}`, `GET /v1/tables`, or a query under `/v1/queries` targets a
  `system` table
- **THEN** the request succeeds exactly as for a non-system table (the flag restricts only the
  modifying `/v1/tables` operations)

### Requirement: Per-table mutations honor role-based access

The per-table mutating endpoints SHALL be authorized by the privilege each requires, held globally or
granted on that table as defined by the `table-access-control` capability: row writes
(`POST /v1/tables/{name}/rows`) require `TABLE_WRITE`, and the schema/metadata mutations — draft save
(`PUT /v1/tables/{name}/schema`), define + materialize (`POST /v1/tables/{name}/schema`), live schema PATCH
(`PATCH /v1/tables/{name}/schema`), and definition update (`PUT /v1/tables/{name}`) — require
`TABLE_MODIFY`. All three schema endpoints SHALL require the same privilege; they SHALL NOT differ in
reachability.

Anything that touches sensitivity SHALL additionally require the clearance `TABLE_SENSITIVE` on the
table, globally or by grant (see `authentication`). That covers changing a column's `sensitive` flag
in either direction, declaring a column `sensitive` on `add`, `PUT .../schema` or `POST .../schema`,
and renaming, dropping or updating a column that is already `sensitive`. `TABLE_GRANT` SHALL NOT be
required for any of it. A mutation that touches no sensitive column and no `sensitive` flag SHALL
remain authorized by `TABLE_MODIFY` alone.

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
  `amount`, whose `modify` access list contains the caller's provider role and whose `sensitive` list
  does not
- **WHEN** the caller sends `PATCH /v1/tables/{name}/schema` with
  `{"update":[{"name":"employee_name","sensitive":false}]}`
- **THEN** the response is `422` naming an unknown column `employee_name`, and the column remains
  sensitive
- **AND WHEN** the same caller sends `{"update":[{"name":"amount","sensitive":true}]}`
- **THEN** the response is `403 forbidden` and `amount` stays non-sensitive
- **AND WHEN** the same caller patches only `amount`'s `description`
- **THEN** the request succeeds

#### Scenario: A modify grant with the clearance changes sensitivity

- **GIVEN** the same table, with the caller's provider role also in its `sensitive` list
- **WHEN** the caller clears `sensitive` on `employee_name` and sets it on `amount`
- **THEN** both changes are applied

#### Scenario: Delete is never authorized by an access role

- **WHEN** a caller holding a `modify` grant but not `TABLE_DELETE` deletes the table
- **THEN** the service responds `403 forbidden`

#### Scenario: System table rejects modification despite access roles

- **GIVEN** a `system` table with a `write` access role for the caller's provider role
- **WHEN** the caller inserts rows
- **THEN** the service rejects the modification (system-owned protection)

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
to anything the caller declared. The body is the whole schema: a member a source omits SHALL be
cleared if a draft or an earlier attempt stored it, so the table never advertises a scan column its author
removed.

The system SHALL validate the schema — both completeness for the table's kind and internal consistency
(see "Schema validation") — before persisting anything or issuing any ClickHouse DDL: a `source` SHALL
have at least one column and a non-empty `ordering_key` whose columns (and `partition_by` column, if
any) are present; an `enrichment` SHALL have a `grain_key` that is a declared column of its
`source_table` and MAY have zero user columns; a `ttl`, when present, SHALL satisfy the "Table TTL"
constraints (declared non-nullable `date`/`timestamp` column, positive `interval`, valid `unit`). An
incomplete or inconsistent schema SHALL be rejected with HTTP 422, leaving the definition untouched
(still `PENDING`/`FAILED`, nothing persisted).

The body SHALL replace any stored draft (see "Save a draft table schema") and SHALL NOT be merged with it. When
another schema write to the table commits while the `CREATE TABLE` runs, the definition SHALL become `ACTIVE` with
the schema the table was created with, not with the other write's. If a policy stored meanwhile makes that schema
unacceptable, the system SHALL undo the `CREATE`, set the definition to `status=FAILED` and return the policy's
refusal.

An `enrichment` whose `source_table` is not `ACTIVE` SHALL be refused with HTTP 409 `conflict` naming the source,
because a source's draft may still drop or retype the column the enrichment is keyed on.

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
caller holds. Declaring any column `sensitive` here SHALL additionally require `TABLE_SENSITIVE` on the
table, globally or granted on the `PENDING` table. Otherwise the request SHALL be rejected with
`403 forbidden` and nothing is materialized. This is the same rule as on `add` (see "Modify table
schema via PATCH"): anything that touches sensitivity needs the clearance, and it keeps an author from
creating a column it could not then see.

#### Scenario: Defining a sensitive column needs the clearance

- **GIVEN** a `PENDING` table whose `modify` list contains the caller's provider role and whose
  `sensitive` list does not
- **WHEN** the caller `POST`s a schema declaring one column `sensitive: true`
- **THEN** the response is `403 forbidden`, and the table stays `PENDING` with no physical table created
- **AND WHEN** the caller's role is added to the table's `sensitive` list and the request is repeated
- **THEN** the table is materialized with that column flagged sensitive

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

#### Scenario: Publishing replaces the draft rather than merging it

- **GIVEN** a `PENDING` source whose saved draft declares columns `event_id`, `seen_at` and `note`,
  `identity_column: "event_id"` and `version_column: "seen_at"`
- **WHEN** `POST /v1/tables/{name}/schema` declares `event_id` and `seen_at` with a valid `ordering_key` and neither
  scan member
- **THEN** the table is `ACTIVE` with those two columns only, and `GET /v1/tables/{name}` carries neither
  `identity_column` nor `version_column`

#### Scenario: A draft saved while the table is being created does not reach the catalog

- **GIVEN** a publish of columns `a` and `b` whose `CREATE TABLE` is running
- **WHEN** `PUT /v1/tables/{name}/schema` saves a draft with columns `a` and `c` before the publish finishes
- **THEN** the table becomes `ACTIVE` with columns `a` and `b` in the catalog and in ClickHouse alike

#### Scenario: An enrichment is not published over an unpublished source

- **GIVEN** a `PENDING` source with a saved draft, and a `PENDING` enrichment of it whose saved draft is keyed on one of
  the source's draft columns
- **WHEN** `POST /v1/tables/{enrichment}/schema` publishes the enrichment
- **THEN** the response is 409 `conflict` naming the source, and no ClickHouse table is created
- **AND WHEN** the source is published first and the request is repeated
- **THEN** the enrichment is `ACTIVE`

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

### Requirement: Table definitions are promoted between environments through catalog export and import

A user table's identity and schema SHALL be exportable and importable as defined by
[catalog-export-import](../catalog-export-import/spec.md), and an import SHALL create a table only through the same create and
define-schema steps as `POST /v1/tables` and `POST /v1/tables/{name}/schema`. Every rule in this capability therefore applies to an
imported table: identifier and reserved-name checks, `max-tables` and `max-columns-per-table`, the write-mode rules and provenance
injection. That capability owns which tables travel (system, OTLP landing, PENDING and FAILED tables do not), how columns travel ("Columns
travel as stored") and the known provenance asymmetry. An import SHALL change an existing table's definition or columns only under
`resolution_policy=OVERWRITE`, only through the same steps as `PUT /v1/tables/{name}` and `PATCH /v1/tables/{name}/schema` with
every rule of those paths in force, and only by the changes that capability's "Updating an existing object" lists: it adds columns
and updates table and column metadata, and never drops, renames or retypes a column or changes a frozen key. It deletes only the
tables it created, and drops only the columns it added, during compensation. Called with `include_access=true`, it also writes
access entries onto existing tables, as that capability's "Access import" defines.

#### Scenario: An imported table obeys the create rules

- **WHEN** a bundle table would bring the target over `max-tables`, or over `max-columns-per-table` once provenance is injected
- **THEN** the import is refused with `422` `catalog_import_invalid` and nothing is written, as a direct create would be refused

#### Scenario: An access import changes no existing table's columns or settings

- **WHEN** a bundle carrying access for an existing table `t` is imported with `resolution_policy=SKIP_IF_EXISTS` and
  `include_access=true`
- **THEN** `t`'s columns, description and settings are unchanged, and only its access entries change

#### Scenario: An update obeys the schema-patch rules

- **WHEN** an `OVERWRITE` import adds a column to an existing table whose physical table already carries a column of that name
- **THEN** the import's `ALTER` is refused as the schema patch's would be, the table is left `ACTIVE` and unchanged, and the import
  compensates

### Requirement: Writes to one table definition wait a bounded time for each other

Every request that writes a table's definition SHALL take turns with the other writes of the same definition, and of
its source's where it rewrites the source's column policies, so none of them writes back state another committed
meanwhile. These requests are an access `PUT` or `DELETE` (see [table-access-control](../table-access-control/spec.md),
"Role-keyed access API"), a metadata update (`PUT /v1/tables/{name}`), a draft save
(`PUT /v1/tables/{name}/schema`), a schema definition (`POST /v1/tables/{name}/schema`), a schema `PATCH` and a table `DELETE`. A write that finds another
holding the definition SHALL wait for it at most the configured lock timeout (`tables.lock-timeout`, ten seconds by
default). When the wait expires the request SHALL be refused with HTTP 409 and machine code `table_busy`, whose
message says another change to the table is in progress; it SHALL change nothing, so it MAY be retried as sent, and
the write holding the definition SHALL complete unaffected. A write that obtains the definition within the timeout
SHALL be judged against the state the earlier write left. Writes to other tables SHALL NOT wait for it. An
enrichment's schema `PATCH` or re-definition SHALL take its source's turn only when it drops or renames a column,
whether or not the source has column policies at that moment; otherwise it SHALL NOT wait for the source's writers or
make them wait.

A schema `PATCH` SHALL hold the definition through its ClickHouse `ALTER`, which may run up to
`clickhouse.ddl.task-timeout`, longer than the lock timeout, so writes to the same table arriving meanwhile MAY be
refused `table_busy`. If the catalog transaction is lost after the `ALTER` ran (for example, the PostgreSQL session
timed out or failed over), ClickHouse holds the change and the catalog does not. Sending the same `PATCH` again SHALL
bring the catalog to it, because an `ALTER` whose column changes are already in place is treated as applied (see
[clickhouse-replication](../clickhouse-replication/spec.md)); a patch that drops a column and adds or renames another
to the same name is the exception, and its retry is refused.

The bound SHALL apply to the wait for the definition alone, not to any other statement of the request. A configured
lock timeout below one millisecond, zero and negative values included, SHALL be refused at startup with a message
naming `tables.lock-timeout`, because PostgreSQL reads a zero lock timeout as no limit at all.

A schema definition whose `CREATE TABLE` has run when its final status change is refused `table_busy` SHALL undo that
`CREATE`, as it does when the `CREATE` itself fails: the table is left not materialized, holding the schema it was
sent as a failed definition does, and the same request sent again succeeds.

#### Scenario: A writer waiting past the lock timeout is refused

- **GIVEN** a change to table `t` that holds its definition for longer than the lock timeout
- **WHEN** another request updates `t`'s description
- **THEN** the request answers `409 table_busy`, `t`'s description is unchanged, and the first change commits as it
  would have

#### Scenario: A write that waits less than the timeout proceeds

- **GIVEN** a change to table `t` that holds its definition for less than the lock timeout
- **WHEN** an access `PUT` on `t` waits for it
- **THEN** the `PUT` proceeds once the change commits, and is judged against the entries that change left

#### Scenario: An enrichment column add does not wait for its source

- **GIVEN** an enrichment `e` of table `t`, and another change holding `t`'s definition
- **WHEN** a schema `PATCH` adds a column to `e`
- **THEN** the `PATCH` answers `200` without waiting for the change on `t` to commit

#### Scenario: A lock timeout under a millisecond is refused at startup

- **WHEN** the service starts with `TABLES_LOCK_TIMEOUT` set to `0`, `500us` or `-1s`
- **THEN** startup fails with a message naming `tables.lock-timeout`

#### Scenario: A schema definition refused busy after its CREATE is retried as sent

- **GIVEN** a schema definition of `t` whose `CREATE TABLE` succeeded, and another change holding `t`'s definition past
  the lock timeout when the definition is to be marked active
- **WHEN** the definition answers `409 table_busy` and is sent again once the other change has committed
- **THEN** the first attempt dropped the table it created, and the second answers `200` with `t` active
