# Spec Delta

## MODIFIED Requirements

### Requirement: System-owned table protection

The system SHALL support a table-level `system` boolean flag on each table definition marking it as
owned and managed by ADAS itself (materialized out of band and, for the seeded tables, populated by
the `data-sync` ingest job or by the service's own run records, writing directly to ClickHouse). The flag SHALL be server-controlled
catalog metadata: it SHALL be set only by database migration, SHALL default to `false` for every
definition, and SHALL NOT be settable, clearable, or otherwise mutable through any `/v1/tables`
request. `POST /v1/tables` SHALL ignore any client-supplied `system` value and always persist a
newly created table as `system=false`; no `/v1/tables` update or schema operation SHALL ever change
`system`. "Ignore" SHALL mean *accepted and not honoured*, not *refused*: the flag is echoed by every
table read, so a caller creating a table from one it read back sends it without choosing to, and a
request body that declines fields it does not declare would otherwise reject that body over a value the
server was always going to overwrite. The four seeded tables — the sources `dial_usage_log`,
`rate_analytics` and `pull_runs` (see [pull-pipeline](../pull-pipeline/spec.md)), and the enrichment
`dial_usage_log_payload` — SHALL be `system=true` after migration.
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
- **THEN** `dial_usage_log`, `rate_analytics`, `pull_runs` and `dial_usage_log_payload` carry `system=true`, and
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
