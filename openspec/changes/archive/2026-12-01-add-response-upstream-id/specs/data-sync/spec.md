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
producer's reported root deployment in `root_deployment`, the id of the upstream the producer chose in `response_upstream_id`, etc.); and the calculated columns (`response_id`,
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

### Requirement: Conditional row emission via a match predicate

The service SHALL emit a target's row conditionally based on an optional `match` block that the
target's mapping MAY declare: an ordered list of conditions, each naming a dotted source path within
the record, a comparison operator (at least `ends-with`, `starts-with`, `equals`, and `contains`), a value, and an
optional case-insensitivity flag (`ignore-case`, default false) that folds case on both sides of the
comparison. The service SHALL emit a row for that target only when ALL declared conditions hold
(logical AND) for the record. A mapping that declares no `match` block SHALL emit a row for every
record. Unknown operators SHALL be rejected at load time (fail-fast), consistent with the closed
transform and deriver registries.

#### Scenario: Record matches the predicate

- **WHEN** a target mapping declares `match` requiring `request.uri` ends-with `/rate` and
  `request.method` equals `POST`, and a record satisfies both
- **THEN** the target emits a row for that record

#### Scenario: Record fails the predicate

- **WHEN** a record fails any one of a target's `match` conditions
- **THEN** the target emits no row for that record

#### Scenario: Case-insensitive condition matches regardless of case

- **WHEN** a target's `match` condition sets `ignore-case: true` (e.g. `request.method` equals `POST`)
  and a record's value differs only in case (e.g. `post`)
- **THEN** the condition holds and the target emits a row for that record

#### Scenario: No predicate emits for all records

- **WHEN** a target mapping declares no `match` block
- **THEN** the target emits a row for every parsed record

#### Scenario: Unknown operator fails startup

- **WHEN** a mapping's `match` block uses an operator that is not registered
- **THEN** the service fails fast at startup rather than loading the mapping


#### Scenario: A condition on the leading characters of a value

- **WHEN** a target's `match` condition requires `response.status` starts-with `2`, and a record reports status `204`
- **THEN** the condition holds, and it does not hold for a record that reports `404` or no status

## ADDED Requirements

### Requirement: Reported upstream id is persisted

The service SHALL persist the id of the model upstream the producer reports for a request, from `response.upstream_id`,
in the `response_upstream_id` column of `dial_usage_log`. It SHALL store the reported value verbatim and SHALL NOT
normalize it, resolve it against any configuration, or derive it from `response_upstream_uri`. `response_upstream_uri`
SHALL stay the reported `response.upstream_uri`.

The column is `Nullable`. A record that carries no `response.upstream_id`, which the producer emits for an upstream
with no id, a deployment without upstreams, a router's own record of a decided request and a feature call, SHALL store
NULL and SHALL be ingested normally rather than dropped. A blank value is stored as NULL, like an absent one. NULL is
therefore the "no upstream id reported" signal, so it never collides with a reported value.

A request the producer sends to a translator carries the id of the upstream it chose for that request although the
translator answers it, and the translator's call back is a separate record naming the upstream that answered. The
service SHALL store each record as reported and SHALL NOT merge them.

#### Scenario: An upstream with an endpoint and an id

- **WHEN** a record reports `response.upstream_uri` `http://up-a/v1` and `response.upstream_id` `a`
- **THEN** the ingested row's `response_upstream_uri` is `http://up-a/v1` and its `response_upstream_id` is `a`

#### Scenario: An upstream with an id and no endpoint

- **WHEN** a record reports `response.upstream_id` `b` and no `response.upstream_uri`
- **THEN** the ingested row's `response_upstream_id` is `b` and its `response_upstream_uri` is NULL

#### Scenario: An upstream with an endpoint and no id

- **WHEN** a record reports `response.upstream_uri` `http://up-a/v1` and no `response.upstream_id`
- **THEN** the ingested row's `response_upstream_uri` is `http://up-a/v1` and its `response_upstream_id` is NULL

#### Scenario: A record that names no upstream

- **WHEN** a record carries neither `response.upstream_uri` nor `response.upstream_id`
- **THEN** the ingested row's `response_upstream_uri` and `response_upstream_id` are both NULL, and the row is
  ingested normally

#### Scenario: A blank id reads as absent

- **WHEN** a record reports `response.upstream_id` as an empty string
- **THEN** the ingested row's `response_upstream_id` is NULL

#### Scenario: An id is stored as reported

- **WHEN** a record reports `response.upstream_id` `Region-1/Primary`
- **THEN** the ingested row's `response_upstream_id` is `Region-1/Primary`

#### Scenario: A pass sent to a translator and the call back

- **WHEN** one request yields a record naming upstream `a`, which was sent to a translator, and a child record whose
  `trace.core_parent_span_id` is the first record's `trace.core_span_id`, naming upstream `b`
- **THEN** the two ingested rows have `response_upstream_id` `a` and `b`

#### Scenario: Rows ingested before the column existed

- **WHEN** `response_upstream_id` is added to a table that already holds rows
- **THEN** those rows read NULL in it until their source blobs are re-ingested

### Requirement: A record for a failed request ingests like any record

A record the producer writes for an error answer it gives itself, or for a stream that breaks after its headers, SHALL
be ingested by the same mapping as any record into `dial_usage_log`. It SHALL NOT be dropped for lacking a field that
the producer omits on such a record, and the service SHALL add no column or setting for it. A member the record omits
SHALL take the absent or blank fallback of its column: NULL for a nullable column, and the kind's zero value for a
non-nullable one, so `deployment` is the empty string and `execution_path` is empty when the producer answered before
it resolved the deployment.

`response_status` SHALL hold the status the producer reports, which is what its client received, and `success` SHALL
stay derived from it, so a stream that breaks after its headers, which keeps the `200` the producer had set, reads as
successful. A record with no `token_usage` SHALL store NULL in `prompt_tokens`, `completion_tokens`, `total_tokens`,
`cached_prompt_tokens`, `cache_creation_tokens`, `total_price` and `deployment_price`, and 0 in `reasoning_tokens`,
which is not nullable.

A count of rows in `dial_usage_log` is therefore a count of passes the producer logged, which includes failed ones. A
consumer that counts answered requests filters on `success`, and on `total_tokens IS NOT NULL` among model calls to
leave out a broken stream, the only failure that keeps a successful status. An answered call whose upstream reported
no usage has no `total_tokens` either.

A failed rate call is a row of `dial_usage_log` only: the `rate_analytics` requirements decide which calls are ratings.

#### Scenario: An error answer before the deployment is resolved

- **WHEN** a record reports `response.status` `403`, a `trace`, a `request`, a `project` and a `user`, and carries no
  `deployment`, `execution_path`, `token_usage` or `response.upstream_uri`
- **THEN** the row is ingested with `response_status` 403 and `success` false, with `deployment` empty,
  `execution_path` empty, the seven nullable token and price columns NULL, `reasoning_tokens` 0 and
  `response_upstream_uri` NULL

#### Scenario: No upstream is left

- **WHEN** a record reports `response.status` `503`, a `deployment`, an `execution_path` and no `token_usage`
- **THEN** the row is ingested with its `deployment`, `response_status` 503, `success` false and NULL token and price
  columns

#### Scenario: A stream that breaks after its headers

- **WHEN** a record reports `response.status` `200`, a `deployment`, a `request.body` and no `token_usage`
- **THEN** the row is ingested with `response_status` 200, `success` true and NULL `total_tokens`

#### Scenario: A refusal by spending limits

- **WHEN** a record reports `response.status` `429` and `spending_limits` with `mode` `enforce`, `cost_object`
  `project-a` and `outcome` `exhausted`
- **THEN** the row is ingested with `budget_outcome` `exhausted`, `spending_limits_mode` `enforce`, and `success` false

#### Scenario: A failed request is not dropped by the dedup-key check

- **WHEN** a record for a failed request carries a `trace.trace_id`, a `trace.core_span_id` and a `request.time`
- **THEN** the row is ingested, as for a record of an answered request

#### Scenario: A failed rate call

- **WHEN** a record for a `POST` to a deployment's `/rate` reports `response.status` `500` and a `request.body` with a
  `rate`
- **THEN** the row is ingested into `dial_usage_log` with `response_status` 500, and no `rate_analytics` row is written
