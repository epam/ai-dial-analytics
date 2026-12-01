## ADDED Requirements

### Requirement: Reported root deployment is persisted

The service SHALL persist the root deployment a producer reports for a record, verbatim, in the `root_deployment`
column of `dial_usage_log`. The producer reports the deployment or route the client called in the request that
started the chain, and every record of one request carries the same value, so a consumer groups a request's spend
by what the user called by grouping on this column and summing `deployment_price`. The service SHALL NOT normalize,
lower-case or resolve the value against any configuration, and SHALL NOT combine it with `deployment`,
`parent_deployment` or the route columns into a derived key.

#### Scenario: A model reached through an alias and a router

- **WHEN** a record reports `deployment` `m`, `parent_deployment` `channel`, `root_deployment` `tier` and
  `execution_path` `["tier", "r1", "channel", "m"]`
- **THEN** the ingested row's `root_deployment` is `tier`, its `deployment` is `m` and its `parent_deployment` is
  `channel`

#### Scenario: A call an interceptor makes

- **WHEN** a record reports `deployment` `guard`, `parent_deployment` `i1`, `root_deployment` `m` and
  `execution_path` `["i1", "i1", "guard"]`
- **THEN** the ingested row's `root_deployment` is `m`, a value its `execution_path` does not contain

#### Scenario: A route the client called

- **WHEN** a record reports `route_name` `vector-store` and `root_deployment` `vector-store`
- **THEN** the ingested row's `route_name` and `root_deployment` are both `vector-store`

#### Scenario: An application's call to an unknown deployment

- **WHEN** a record carries no `deployment` and reports `root_deployment` `my-app`
- **THEN** the ingested row's `root_deployment` is `my-app`

### Requirement: An absent root deployment reads NULL

`root_deployment` is `Nullable`. A record that carries no `root_deployment`, which the producer emits when it
answered the client's own call before resolving the deployment or route, when the producer predates the field, and
when a producer version that predates it minted the call's key, SHALL store NULL and SHALL be ingested normally. A blank value SHALL be stored as NULL, like an absent
one. The service SHALL NOT fill an absent value from `execution_path`, `parent_deployment` or `deployment`, at
ingest or for rows already stored: with an interceptor the path starts with the interceptor, so such a value would
name the wrong deployment.

#### Scenario: A record without a root deployment

- **WHEN** a record carries no `root_deployment`
- **THEN** the ingested row's `root_deployment` is NULL, and the row is ingested normally

#### Scenario: The root is not taken from the call path

- **WHEN** a record carries no `root_deployment` and reports `execution_path` `["i1", "m"]` and `deployment` `m`
- **THEN** the ingested row's `root_deployment` is NULL

#### Scenario: A blank root deployment reads as absent

- **WHEN** a record reports `root_deployment` as an empty string
- **THEN** the ingested row's `root_deployment` is NULL

#### Scenario: Rows ingested before the column existed

- **WHEN** the `root_deployment` column is added to a table that already holds rows
- **THEN** those rows read NULL in the column until their source blobs are re-ingested

## MODIFIED Requirements

### Requirement: Target tables are provisioned by versioned ClickHouse migrations

By default the service SHALL provision the target ClickHouse tables (`dial_usage_log` and
`dial_usage_log_payload`) and the ingest ledger table (`_dial_internal_ingested_blob`) on startup by running Flyway migrations under `classpath:db/migration` over
the ClickHouse JDBC driver, using the writer credential (which must therefore additionally hold
`CREATE TABLE` grants, and `ALTER ADD COLUMN` and `ALTER DROP COLUMN` on `dial_usage_log`, among the `ALTER`
sub-privileges `docs/clickhouse-server.md` lists). Provisioning SHALL be gated by
`clickhouse.migrations.enabled` (default true) and SHALL run before any sync run or startup schema
validation; a migration failure SHALL abort startup.

The migrations SHALL provision **replicated** tables in the session database, which is a `Replicated` database
(see the `clickhouse-replication` spec). Every table a migration creates SHALL use the `Replicated` counterpart
of the engine the migration declares (`MergeTree` → `ReplicatedMergeTree`, `ReplacingMergeTree(v)` →
`ReplicatedReplacingMergeTree(v)`), with no Keeper path or replica arguments, and SHALL set
`replicated_deduplication_window = 0` and `replicated_deduplication_window_for_async_inserts = 0`.

Applied migrations are checksummed, so their files SHALL NOT be edited to achieve this. Instead the service SHALL
act immediately before Flyway applies a pending migration that declares
`CREATE TABLE IF NOT EXISTS <table> … ENGINE = <engine>`. At that point the service SHALL create `<table>` itself
from that statement, with the engine replaced by its `Replicated` counterpart and the two deduplication settings
added to the statement's own settings. The migration's statement then finds the table and does nothing. The
Flyway history table SHALL likewise be created as a `ReplicatedMergeTree` with the same settings before Flyway
first reads it, so every replica sees one migration history. It SHALL be pre-created only into a database that is
empty or already holds it: a database holding other tables but no history table keeps Flyway's own refusal to
migrate a non-empty schema, instead of replaying every migration over tables provisioned some other way.

A migration written after this requirement SHALL declare its `Replicated*MergeTree` engine and the two
deduplication settings itself. The migrations SHALL run once for the database: a replica that joins later
receives every table, and their current definitions, from the `Replicated` database rather than by running
migrations.

When migrations are disabled, the service SHALL issue no DDL and the operator SHALL provision the tables out of
band by applying the replicated form of the same migration DDL, in version order: the `CREATE TABLE`
(`src/main/resources/db/migration/clickhouse/V1__create_dial_usage_log.sql`) followed by every later
migration that alters it or creates a sibling table. An operator who skips a later migration SHALL be
stopped by startup schema validation rather than ingesting against a stale table. The ingest ledger table is
not an ingest target, but startup schema validation SHALL cover it as well, so a deployment that skipped its
migration does not start.

Whether applied by Flyway or by an operator, the `dial_usage_log` definition SHALL declare the `events`
column set: a synthetic `event_id UUID` and an `event_kind` classifier; the direct columns carried from
the source (timestamps, ids, `user_hash`, tokens — including the producer's reported cache-write count
in `cache_creation_tokens` — prices, the producer's reported `operation_duration_ms`, the producer's
reported route in `route_name` and `route_type`, the producer's reported spending-limits check in
`spending_limits_mode`, `budget_cost_object`, `budget_outcome`, `budget_policy` and `budget_assignment`, the
producer's reported root deployment in `root_deployment`, etc.); and the calculated columns (`response_id`,
`reasoning_tokens`, `number_request_messages`, `success`, `mcp_method`, `mcp_tool_call_name`,
`request_body_bytes`, `response_body_bytes`). It SHALL NOT declare the five verbatim-content columns — the three bodies and the two JSON documents. They were created by
`V1`/`V7`, moved to `dial_usage_log_payload` by `V10` and the mapping cutover, and dropped from
`dial_usage_log` by `V11`; the migration set as a whole therefore leaves them on the payload table
only. The two `*_bytes` columns SHALL survive that drop, because they size a payload without holding
one and must remain answerable past the payload table's retention.

On `dial_usage_log_payload`, the JSON columns use ClickHouse's `JSON` type, which is generally
available across the supported server range (ClickHouse **25.3 LTS or newer**, verified through
**26.8 LTS**) and SHALL require no experimental enablement setting; the body columns use the
`AES_256_GCM_SIV` codec, which requires a server-side encryption key or `CREATE TABLE` fails. That key
SHALL also be required to provision `dial_usage_log` from scratch, because `V1` creates its body
columns under the same codec before `V11` drops them. For record-level deduplication to function,
`dial_usage_log` SHALL use the `ReplicatedReplacingMergeTree` engine versioned by `_ingested_at`, with a sort key
(`ORDER BY`) ending in the deduplication key columns `trace_id` and `core_span_id`, partitioned by
`toYYYYMMDD(request_time)`. The definition SHALL also pin UTC on its timestamp columns, store monetary
columns as `Decimal`, store `response_status` as `UInt16`, declare the producer-optional columns as
`Nullable` — including every producer-reported token count, the two route columns, the five spending-limit columns
and `root_deployment` — and apply a row-level retention `TTL`.

Each table SHALL leave exactly one column to a table-side `DEFAULT` and populate every other column its
mapping declares: `_ingested_at` on `dial_usage_log`, `_updated_at` on `dial_usage_log_payload`.

#### Scenario: Service provisions the table on startup

- **WHEN** migrations are enabled (the default) and the service starts
- **THEN** Flyway applies the `db/migration` DDL with the writer credential, creating `dial_usage_log`,
  `dial_usage_log_payload` and `_dial_internal_ingested_blob` if they do not exist, before any sync run or schema
  validation
- **AND** each of them is a `Replicated*MergeTree` table with insert deduplication disabled

#### Scenario: JSON columns provision without an experimental flag

- **WHEN** the table is provisioned on a supported server version (ClickHouse 25.3 LTS or newer,
  verified through 26.8 LTS) with no `allow_experimental_json_type` setting configured
- **THEN** the `CREATE TABLE` for the `jwt_claims`/`request_tags` `JSON` columns succeeds, because the
  `JSON` type is generally available on that version

#### Scenario: Migration failure aborts startup

- **WHEN** a startup migration fails (e.g. the writer credential lacks `CREATE TABLE` or a required
  server-side feature is unavailable)
- **THEN** the service fails to start rather than proceeding to run sync against an unprovisioned table

#### Scenario: Migrations disabled — operator provisions out of band

- **WHEN** `clickhouse.migrations.enabled` is false
- **THEN** the service issues no DDL and inserts into the tables the operator provisioned out of band
  from the replicated form of the same migration DDL

#### Scenario: Operator misses a later migration

- **WHEN** `clickhouse.migrations.enabled` is false and the operator provisioned `dial_usage_log` from
  the `CREATE TABLE` alone, omitting the later migration that creates `dial_usage_log_payload`
- **THEN** startup schema validation fails, because the payload mapping cannot be reconciled against a
  table that does not exist, and the service does not start

#### Scenario: Table definition supports record-level dedup

- **WHEN** the tables are provisioned (by Flyway or by an operator) from the migration DDL
- **THEN** `dial_usage_log` is a `ReplicatedReplacingMergeTree` whose sort key ends in `trace_id` and
  `core_span_id`, and `dial_usage_log_payload` is a `ReplicatedReplacingMergeTree` ordered by `event_id`, so
  re-ingested rows for the same span collapse on merge in both

#### Scenario: Every user column is populated

- **WHEN** the tables are provisioned and ingestion runs with the shipped mappings
- **THEN** every column of each table that its mapping declares is populated by that mapping, and the
  only columns left to a value the mapping did not supply are the two table-side defaults
  (`_ingested_at`, `_updated_at`)

#### Scenario: Operator misses the ledger migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator
  provisioned every ingest table but not `_dial_internal_ingested_blob`
- **THEN** startup schema validation fails and the service does not start

#### Scenario: A pending CREATE migration provisions a replicated table

- **GIVEN** an empty `Replicated` session database
- **WHEN** the service starts and Flyway reaches a pending migration that declares
  `CREATE TABLE IF NOT EXISTS _dial_internal_ingested_blob … ENGINE = ReplacingMergeTree(ingested_at)`
- **THEN** `_dial_internal_ingested_blob` exists as `ReplicatedReplacingMergeTree(ingested_at)` with insert
  deduplication disabled, and the migration is recorded as applied with its unchanged checksum

#### Scenario: Every replica sees one migration history

- **GIVEN** a `Replicated` database with two replicas, migrated through the first
- **WHEN** the service later starts with `clickhouse.host` pointing at the second replica
- **THEN** Flyway finds every migration already applied and runs none of them again

#### Scenario: A replica that joins later needs no migration run

- **GIVEN** a migrated `Replicated` database with one replica
- **WHEN** a second replica joins the database
- **THEN** it holds every provisioned table, at its current definition, without the service running a migration

#### Scenario: Operator misses the root-deployment migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `root_deployment` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares a column the table lacks, and the
  service does not start

### Requirement: Fail-fast startup validation against the table schema

On startup, before any sync run can execute, the service SHALL introspect the target table's actual
columns and types (via `DESCRIBE TABLE`) and reconcile them with the configured mapping. Every
configured column MUST exist in the table, and each configured extraction kind MUST be compatible with
the table column's declared type, normalizing `Nullable(...)`, `LowCardinality(...)`, `Decimal`,
unsigned-integer, `UUID`, `Bool`, `JSON`, and timezone-qualified `DateTime` spellings before comparison.
A column declared `nullable` in the mapping MUST be backed by a `Nullable(...)` table column, and a
column not declared nullable MUST NOT be. If reconciliation fails, the service SHALL refuse to start
and SHALL report the offending column(s). Schema validation itself SHALL issue no DDL — it only
introspects via `DESCRIBE TABLE`; table provisioning, when enabled, has already run in the earlier
Flyway migration step. Table columns that the mapping does not populate — a column with a table-side
default (e.g. `_ingested_at`), or any column an operator's overridden mapping chooses to omit — MAY be
absent from the mapping.

With validation off (`sync.validate-schema=false`), nothing reconciles the mapping with the table. ClickHouse drops a
row key the table has no column for, so the rows of a configured column the table lacks are written without its
value and their blobs are recorded as ingested. Applying every migration is then the operator's: rows written
before the missing migration is applied stay without the value until their blobs are re-ingested.

#### Scenario: Matching mapping starts cleanly

- **WHEN** every configured column exists in the target table with a compatible type and matching
  nullability
- **THEN** the service starts and the scheduled sync job is allowed to run

#### Scenario: Mismatched mapping prevents startup

- **WHEN** a configured column is missing from the target table, its kind is incompatible with the
  table column's type, or its declared nullability disagrees with the table column
- **THEN** the service fails to start and reports the offending column(s)

#### Scenario: Unmapped table-default column is permitted

- **WHEN** the table declares a column populated by a table-side default (`_ingested_at`) and the
  mapping does not declare it
- **THEN** reconciliation succeeds, because the mapping need not populate every table column

#### Scenario: Validation off and a mapped column missing

- **WHEN** schema validation is off and the mapping declares a column the target table lacks, as when its migration
  was skipped with migrations disabled
- **THEN** the rows are written without that column's value, their blobs are recorded in the ingest ledger, and
  they keep no value there until the migration is applied and the blobs are re-ingested

