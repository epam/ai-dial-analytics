# Spec Delta

## ADDED Requirements

### Requirement: Reported API key is persisted

The service SHALL persist the producer's top-level `api_key` object verbatim in two `Nullable` columns of
`dial_usage_log`: `api_key_id` SHALL hold `api_key.id` and `api_key_uid` SHALL hold `api_key.uid`. Neither SHALL be
derived from another column. A record without the object, or an object without a member, SHALL store NULL in the
column it lacks and SHALL be ingested normally. A blank value SHALL be stored as NULL.

#### Scenario: A key managed through the producer's API

- **WHEN** a record reports `api_key` with `id` `keys/platform/app-a` and `uid` `00000000-0000-4000-8000-000000000001`
- **THEN** the ingested row's `api_key_id` is `keys/platform/app-a` and its `api_key_uid` is
  `00000000-0000-4000-8000-000000000001`

#### Scenario: A key from a producer config file has no uid

- **WHEN** a record reports `api_key` with `id` `keys/platform/app-a` and no `uid`
- **THEN** the ingested row's `api_key_id` is `keys/platform/app-a` and its `api_key_uid` is NULL

#### Scenario: A token caller

- **WHEN** a record carries no `api_key`, as the producer writes for a caller with a token
- **THEN** the ingested row's `api_key_id` and `api_key_uid` are NULL, and the row is ingested normally

#### Scenario: The key is independent of the spending-limits columns

- **WHEN** a record carries no `spending_limits` and reports `api_key` with `id` `keys/platform/app-a`
- **THEN** the ingested row's `spending_limits_mode` is NULL and its `api_key_id` is `keys/platform/app-a`

#### Scenario: A blank key reads as absent

- **WHEN** a record reports `api_key` with an empty `id` and an empty `uid`
- **THEN** the ingested row's `api_key_id` and `api_key_uid` are NULL

#### Scenario: Rows ingested before the key columns existed

- **WHEN** `api_key_id` and `api_key_uid` are added to a table that already holds rows
- **THEN** those rows read NULL in both columns until their source blobs are re-ingested

### Requirement: Reported router pick is persisted

The service SHALL persist the producer's top-level `selection` object verbatim in two `Nullable` columns of
`dial_usage_log`: `selection_router` SHALL hold `selection.router` and `selection_attempt` SHALL hold
`selection.attempt` as a `long`. The producer writes the object only on the row of the deployment that served a
request a router decided. A record without it SHALL store NULL in both columns and SHALL be ingested normally.

#### Scenario: The router's first pick served

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `1`
- **THEN** the ingested row's `selection_router` is `router-a` and its `selection_attempt` is `1`

#### Scenario: A fallback served

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `3`
- **THEN** the ingested row's `selection_attempt` is `3`

#### Scenario: A row without a router pick

- **WHEN** a record carries no `selection`, as the producer writes for the router's own row, a row below the serving
  one, and every row of a request no router decided
- **THEN** the ingested row's `selection_router` and `selection_attempt` are NULL

#### Scenario: An unreadable attempt

- **WHEN** a record reports `selection` with `router` `router-a` and `attempt` `"first"`
- **THEN** the ingested row's `selection_router` is `router-a`, its `selection_attempt` is NULL, and the coercion
  failure is counted

### Requirement: Reported cache writes per TTL are persisted

The service SHALL persist the producer's `token_usage.prompt_tokens_details.cache_write_tokens_by_ttl` object, cache
TTL to tokens, verbatim in the `JSON` column `cache_creation_tokens_by_ttl` of `dial_usage_log`, whatever TTL keys it
carries. It SHALL NOT be derived from or checked against `cache_creation_tokens`. A record without the object SHALL
store the empty object `{}`.

#### Scenario: A split by two TTLs

- **WHEN** a record reports `cache_write_tokens` `500` and `cache_write_tokens_by_ttl` `{"1h": 300, "5m": 200}`
- **THEN** the ingested row's `cache_creation_tokens` is `500`, and
  `json_extract_long(cache_creation_tokens_by_ttl, '1h')` reads `300` and `'5m'` reads `200`

#### Scenario: A TTL the service has not seen before

- **WHEN** a record reports `cache_write_tokens_by_ttl` `{"24h": 100}`
- **THEN** the ingested row stores it as reported, and `json_extract_long(cache_creation_tokens_by_ttl, '24h')`
  reads `100`, with no schema or mapping change

#### Scenario: A split that covers part of the cache writes

- **WHEN** a record reports `cache_write_tokens` `500` and `cache_write_tokens_by_ttl` `{"1h": 300}`
- **THEN** the ingested row stores `500` and `{"1h": 300}` as reported, and the record is not rejected

#### Scenario: A record without a split

- **WHEN** a record carries no `cache_write_tokens_by_ttl`, as a producer predating it writes, and as it writes for an
  upstream that reports no split
- **THEN** the ingested row's `cache_creation_tokens_by_ttl` is `{}`, and
  `json_extract_long(cache_creation_tokens_by_ttl, '1h')` reads `0`

#### Scenario: A split that is not an object parks its blob

- **WHEN** a record of a blob reports `cache_write_tokens_by_ttl` as the number `300`
- **THEN** no fallback is stored in its place: ClickHouse refuses the value for the `JSON` column, the batch split
  isolates the blob, and the blob is recorded in the failure ledger as `rejected_by_server` with none of its rows written,
  while the other blobs of the batch are ingested

#### Scenario: Rows ingested before the column existed

- **WHEN** `cache_creation_tokens_by_ttl` is added to a table that already holds rows
- **THEN** those rows read `{}` until their source blobs are re-ingested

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
producer's reported root deployment in `root_deployment`, the id of the upstream the producer chose in `response_upstream_id`, the producer's reported MCP outcome in
`mcp_outcome` and `mcp_error_code`, the producer's reported cost object in `cost_object_id` and `cost_object_source`,
the producer's reported API key in `api_key_id` and `api_key_uid`, the producer's reported router pick in
`selection_router` and `selection_attempt`, the producer's reported cache writes per TTL in
`cache_creation_tokens_by_ttl`, etc.); and the calculated columns (`response_id`,
`reasoning_tokens`, `number_request_messages`, `success`, `mcp_method` and `mcp_tool_call_name` (from the producer's
reported MCP call, else from the request body), `request_body_bytes`, `response_body_bytes`). It SHALL NOT declare the five verbatim-content columns — the three bodies and the two JSON documents. They were created by
`V1`/`V7`, moved to `dial_usage_log_payload` by `V10` and the mapping cutover, and dropped from
`dial_usage_log` by `V11`; the migration set as a whole therefore leaves them on the payload table
only. The two `*_bytes` columns SHALL survive that drop, because they size a payload without holding
one and must remain answerable past the payload table's retention.

On `dial_usage_log_payload`, the JSON columns, and on `dial_usage_log`, `cache_creation_tokens_by_ttl`, use
ClickHouse's `JSON` type, which is generally
available across the supported server range (ClickHouse **26.3 LTS or newer**, verified through
**26.8 LTS**) and SHALL require no experimental enablement setting; the body columns use the
`AES_256_GCM_SIV` codec, which requires a server-side encryption key or `CREATE TABLE` fails. That key
SHALL also be required to provision `dial_usage_log` from scratch, because `V1` creates its body
columns under the same codec before `V11` drops them. For record-level deduplication to function,
`dial_usage_log` SHALL use the `ReplicatedReplacingMergeTree` engine versioned by `_ingested_at`, with a sort key
(`ORDER BY`) ending in the deduplication key columns `trace_id` and `core_span_id`, partitioned by
`toYYYYMMDD(request_time)`. The definition SHALL also pin UTC on its timestamp columns, store monetary
columns as `Decimal`, store `response_status` as `UInt16`, declare the producer-optional columns as
`Nullable` — including every producer-reported token count, the two route columns, the five spending-limit columns,
`root_deployment`, `mcp_outcome`, `mcp_error_code`, `cost_object_id`, `cost_object_source`, `api_key_id`, `api_key_uid`,
`selection_router` and `selection_attempt` — and apply a row-level retention `TTL`. `cache_creation_tokens_by_ttl`
SHALL be a non-nullable `JSON` column, because ClickHouse has no `Nullable(JSON)`; the empty object `{}` is its
absent value.

Each table SHALL leave exactly one column to a table-side `DEFAULT` and populate every other column its
mapping declares: `_ingested_at` on `dial_usage_log`, `_updated_at` on `dial_usage_log_payload`.

#### Scenario: Service provisions the table on startup

- **WHEN** migrations are enabled (the default) and the service starts
- **THEN** Flyway applies the `db/migration` DDL with the writer credential, creating `dial_usage_log`,
  `dial_usage_log_payload` and `_dial_internal_ingested_blob` if they do not exist, before any sync run or schema
  validation
- **AND** each of them is a `Replicated*MergeTree` table with insert deduplication disabled

#### Scenario: JSON columns provision without an experimental flag

- **WHEN** the table is provisioned on a supported server version (ClickHouse 26.3 LTS or newer,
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

#### Scenario: Operator misses the MCP outcome migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `mcp_outcome` and `mcp_error_code` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

#### Scenario: Operator misses the cost object migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `cost_object_id` and `cost_object_source` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

#### Scenario: Operator misses the API key, router pick and cache TTL migration

- **WHEN** `clickhouse.migrations.enabled` is false, schema validation is enabled, and the operator upgrades
  without applying the migration that adds `api_key_id`, `api_key_uid`, `selection_router`, `selection_attempt` and
  `cache_creation_tokens_by_ttl` to `dial_usage_log`
- **THEN** startup schema validation fails, because the shipped mapping declares columns the table lacks, and the
  service does not start

### Requirement: A value that fails to coerce to its column's kind is counted and falls back like an absent one

The service SHALL read a present source value as its column's extraction kind strictly. A value the kind cannot
represent SHALL NOT be replaced by an invented value. A present value means one that is neither missing nor
JSON `null`.

| Kind            | Accepts                                                                                                                         |
|-----------------|---------------------------------------------------------------------------------------------------------------------------------|
| `long`          | An integral number that fits a signed 64-bit integer, or text whose trimmed form parses as one.                                 |
| `double`        | A number, or text whose trimmed form parses as a decimal; the producer's decimal value is preserved exactly.                    |
| `bool`          | `true` or `false`; the number `0` or `1`; the text `true`, `false`, `0` or `1` in any case, trimmed.                             |
| `array<string>` | An array. A scalar element is read as its text; an object or array element is read as its JSON text, as the `string` kind does. |
| `string`        | Any value. A scalar is read as its text; an object or array is read as its JSON text.                                           |
| `object`        | Any value, carried as it is.                                                                                                    |

Blank text, meaning text that is empty after trimming, SHALL be **absent** for every kind other than `string`
and `object`. It takes the column's absent/blank fallback and is not a coercion failure.

Reading a number SHALL fail rather than spend unbounded work, or yield a value the column cannot store:
- text longer than 100 characters, after trimming, SHALL NOT be parsed as a number;
- a decimal whose exponent is wider than 76 digits either way SHALL NOT be read, because that is beyond the
  widest ClickHouse `Decimal`;
- a number that is not finite, such as `1e400`, SHALL NOT be read either.

Each of these is a coercion failure of that field alone. It SHALL NOT fail the record or the blob.

Any other present value is a **coercion failure**. Examples:
- a fractional number, a boolean, an object or an out-of-range number for `long`;
- unparseable text for `long` or `double`;
- any other number or text for `bool`;
- a scalar or an object for `array<string>`.

A coercion failure SHALL take the column's absent/blank fallback: the configured default; otherwise `null` if
the column is nullable; otherwise the kind's zero value. A nullable column therefore records the value as
missing rather than as a false zero. A non-nullable column still inserts safely.

The kind decides what is read, not the column's storage type. A `long` value within the signed 64-bit range is
read even when the target column is narrower, for example `UInt16`. Out-of-range values are left to the table's
own type.

The derivers that read a number or a boolean from a present value SHALL apply the same rule and SHALL report a
failure to the mapping rather than their own fallback:
- `json-extract-uint`, which also refuses a negative number, since it fills unsigned columns;
- the HTTP-success predicate, for its `response.status` read;
- the rate normalizer, for a value that is neither a boolean, an integer, text that parses as one, nor blank
  text.

A deriver reading several sources takes the first source in which the value is present. When that value is
unreadable, it is a failure, and later sources SHALL NOT be tried, just as a readable value in an earlier source
wins over a later one.

A failure SHALL then be counted and fall back against the derived column, as for a mapped column. A deriver's
documented result for an **absent** value is unchanged. A failure is only a present value that cannot be read.
For example, the HTTP-success predicate still yields `false` for an absent status, and the length and
byte-count derivers still yield `0`.

Every coercion failure SHALL increment the counter `sync.values.coercion.failures`, tagged by `table`,
`column` and `kind`. It is attributed to the target table and column rather than to the ingest path, like the
inline-file counters, because every path writes through the same mapping.

The counter SHALL be the alerting signal for values lost this way: a coercion failure is not recorded in the failure
ledger and its blob is not parked, so an increase of `sync.values.coercion.failures` on any series means rows were
stored with a fallback in place of a producer value. It resets when the service restarts, so an alert SHALL compare
increases over a window rather than the counter's value.

The service SHALL also log a coercion failure at WARN, naming the table, the column, the kind, the JSON type of
the producer value and the blob. For a failure a deriver reported, it names `DERIVED` instead of the JSON type,
since the deriver read the value inside its sources. It SHALL write at most one such line per table and column per minute. The
first line after a quiet period SHALL carry the number of failures not logged since the previous line. The log
SHALL NOT include the value itself, since a field mapped as a number can carry arbitrary producer text.

Values are read this way for rows ingested from when the service runs it. Rows already stored keep the values
the earlier lenient reading gave them, and an operator backfill that includes already-ingested blobs applies
the strict reading to a range.

#### Scenario: Unreadable text in a nullable long column is stored as null

- **WHEN** a record's `token_usage.prompt_tokens` is the text `"abc"` and `prompt_tokens` is a nullable `long`
  column with no default
- **THEN** the row stores `null` for `prompt_tokens`, and `sync.values.coercion.failures{table=dial_usage_log,
  column=prompt_tokens, kind=long}` is incremented by one

#### Scenario: A fractional number is not truncated into a long column

- **WHEN** a record's `operation_duration_ms` is `12.7` and the column is a non-nullable `long` with no
  default
- **THEN** the row stores `0`, the kind's zero, rather than `12`, and the coercion failure is counted

#### Scenario: Numeric text is read as a number

- **WHEN** a record's `token_usage.total_tokens` is the text `" 42 "`
- **THEN** the row stores `42` and nothing is counted

#### Scenario: Blank text is absent, not a failure

- **WHEN** a record's `token_usage.total_tokens` is the text `""` and the column is nullable
- **THEN** the row stores `null` and the coercion-failure counter is not incremented

#### Scenario: A decimal price given as text keeps its precision

- **WHEN** a record's `token_usage.price` is the text `"0.000123"`
- **THEN** the row stores exactly `0.000123`, and nothing is counted

#### Scenario: An unreadable boolean is counted

- **WHEN** a `bool` column's source value is the text `"yes"`
- **THEN** the column takes its fallback and the coercion failure is counted, rather than the value being
  stored as `false` silently

#### Scenario: Structured array elements keep their content

- **WHEN** an `array<string>` column's source is `["a", {"k": 1}]`
- **THEN** the row stores the list `a`, `{"k":1}`, rather than `a` and an empty string

#### Scenario: A scalar for an array column is counted

- **WHEN** an `array<string>` column's source value is the text `"a"`
- **THEN** the column takes its fallback and the coercion failure is counted

#### Scenario: An unreadable number in a deriver is counted against the derived column

- **WHEN** the value at `usage.completion_tokens_details.reasoning_tokens` that `json-extract-uint` reads for
  `reasoning_tokens` is the text `"n/a"`
- **THEN** `reasoning_tokens` takes its fallback rather than `0` from the deriver, and
  `sync.values.coercion.failures{column=reasoning_tokens, kind=long}` is incremented

#### Scenario: An absent deriver input is not a failure

- **WHEN** a record has no `response.status`
- **THEN** `success` is `false` as before, and nothing is counted

#### Scenario: Repeated failures are logged once per minute per column

- **WHEN** one thousand records in a minute carry unreadable text in `prompt_tokens`
- **THEN** one WARN line names the table, column, kind, JSON type and blob without the value, the counter
  increases by one thousand, and the next line for that column after the minute reports how many were not
  logged

#### Scenario: A coercion failure is visible to an alert, not in the failure ledger

- **WHEN** a record's `token_usage.prompt_tokens` is the text `"abc"`
- **THEN** `sync.values.coercion.failures{table=dial_usage_log, column=prompt_tokens, kind=long}` increases, no failure
  is recorded in the failure ledger, and the blob is recorded as ingested
