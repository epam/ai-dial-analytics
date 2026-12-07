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
`mcp_outcome` and `mcp_error_code`, etc.); and the calculated columns (`response_id`,
`reasoning_tokens`, `number_request_messages`, `success`, `mcp_method` and `mcp_tool_call_name` (from the producer's
reported MCP call, else from the request body), `request_body_bytes`, `response_body_bytes`). It SHALL NOT declare the five verbatim-content columns — the three bodies and the two JSON documents. They were created by
`V1`/`V7`, moved to `dial_usage_log_payload` by `V10` and the mapping cutover, and dropped from
`dial_usage_log` by `V11`; the migration set as a whole therefore leaves them on the payload table
only. The two `*_bytes` columns SHALL survive that drop, because they size a payload without holding
one and must remain answerable past the payload table's retention.

On `dial_usage_log_payload`, the JSON columns use ClickHouse's `JSON` type, which is generally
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
`root_deployment`, `mcp_outcome` and `mcp_error_code` — and apply a row-level retention `TTL`.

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

### Requirement: Closed named deriver registry

The service SHALL support a fixed, named set of **derivers** — derivation functions that compute a
column value from one or more source nodes of the parsed record — referenced by columns in the
mapping, and SHALL NOT support arbitrary user-supplied expressions or code. A derived column entry
SHALL declare a `derive` name, an ordered non-empty `sources` list of dotted JSON paths, and MAY
declare an `args` map of static parameters; it MUST NOT also declare a `source`. The registry SHALL
include derivers sufficient to populate the calculated `events` columns: a deterministic UUID hash
over its concatenated sources (for `event_id`); a request-URI classifier (for `event_kind`); JSON
sub-document field extractors that re-parse a source value that is itself a JSON string (or read it
directly when already an object) and read a dotted `args.path` as a string or as an unsigned integer
(for `response_id`, `reasoning_tokens`, `rate_analytics.rate_raw`);
an **MCP call reader** that reads a member of the producer's reported `mcp` object and, only for a record without
one, derives it from the request body (for `mcp_method` and `mcp_tool_call_name`);
a JSON array length (for `number_request_messages`); a byte length of a source string (for
`request_body_bytes`, `response_body_bytes`); an HTTP-success predicate over `response.status`
(for `success`); and a **rate normalizer** that reads a JSON `rate` value at `args.path` and
normalizes it to a signed integer (for `rate_analytics.rate`) — a numeric value passes through as its
integer value, boolean `true` maps to `1` and `false` maps to `0`, and an absent or blank value yields
null (subject to the column's nullability fallback). A column referencing a deriver name that is not
in the registry, a derived column missing its `sources` list, a JSON-extraction column without
`args.path`, or an MCP call reader column whose `sources` are not exactly `mcp` then the request body,
SHALL cause a fatal configuration error at load time.

The **string extractor** reads whatever scalar the path resolves to, not only a JSON string: a boolean
member SHALL yield the text `true` or `false`, a numeric member SHALL yield its literal text, and a
string member SHALL yield its unquoted content. A member that is an object or an array SHALL yield no
value, so the column takes its absent/blank fallback rather than a serialized document. This is a
statement of shipped behavior, made explicit because a column may depend on it to preserve the
submitted form of a polymorphic field (`rate_analytics.rate_raw`) rather than merely to read text.

A JSON-extraction deriver reads only sources that parse as a JSON document; a source that does not
(such as an SSE transcript) SHALL be skipped as if absent. A value the producer also reports outside
the response payload SHALL therefore be mapped from that report rather than derived from the payload,
so that its column does not depend on the response being a parseable document.

#### Scenario: Derived column is computed by its named deriver

- **WHEN** a column declares a `derive` name with a `sources` list (and optional `args`)
- **THEN** the inserted value is computed by the named deriver from the resolved source nodes, then
  subjected to the same absent/blank fallback (default, else null if nullable, else the kind's zero
  value) as a mapped column

#### Scenario: event_id is deterministic across re-ingests

- **WHEN** two records share the same `trace_id` and `core_span_id`
- **THEN** the configured `event_id` deriver produces the identical UUID for both, so it is a stable
  proxy for the natural `(trace_id, core_span_id)` deduplication key

#### Scenario: Embedded-JSON extraction reads a nested field

- **WHEN** a JSON-extraction deriver is configured with ordered `sources` and an `args.path`, and the
  first source whose value is present parses as a JSON document
- **THEN** the deriver returns that document's value at `args.path`, falling through to the next source
  when an earlier source is absent or lacks the path

#### Scenario: Unparseable source is skipped

- **WHEN** every source of a JSON-extraction deriver holds text that is not a JSON document (such as an
  SSE event stream)
- **THEN** the deriver yields no value and the column takes its absent/blank fallback, rather than the
  ingest failing

#### Scenario: rate normalizer maps booleans and numbers

- **WHEN** the rate-normalizer deriver reads a `rate` value at its `args.path` that is `true`, `false`,
  or a number
- **THEN** it yields `1`, `0`, or the number's integer value respectively, and null when the value is
  absent or blank

#### Scenario: String extractor preserves a non-string scalar's submitted form

- **WHEN** the string-extractor deriver reads a value at its `args.path` that is `true`, `false`, or a
  number
- **THEN** it yields the text `true`, `false`, or the number's literal text respectively, so that a
  boolean submission stays distinguishable from the numeric value the rate normalizer maps it to

#### Scenario: String extractor yields no value for a non-scalar

- **WHEN** the string-extractor deriver reads a value at its `args.path` that is an object or an array
- **THEN** it yields no value and the column takes its absent/blank fallback, rather than serializing
  the document or failing the ingest

#### Scenario: Unknown or malformed deriver entry is rejected

- **WHEN** a column references a deriver name that is not in the registry, or declares `derive` without
  a non-empty `sources` list, or declares both `source` and `derive`
- **THEN** the service fails to load the mapping with a configuration error

#### Scenario: The MCP call reader prefers the reported object

- **WHEN** a column declares the MCP call reader with sources `mcp` and `request.body`, and the record has an `mcp`
  object
- **THEN** the value is read from that object alone, and the request body is not read even when the object lacks
  the member

#### Scenario: Unknown MCP call field is rejected

- **WHEN** a column declares the MCP call reader with an `args.field` other than `method` or `tool`, or with none
- **THEN** the service fails to load the mapping with a configuration error

#### Scenario: MCP call reader with other sources is rejected

- **WHEN** a column declares the MCP call reader with `sources` other than exactly `[mcp, request.body]`, such as
  `[request.body]` alone or the two in the other order
- **THEN** the service fails to load the mapping with a configuration error, rather than storing an empty value on
  every row

#### Scenario: JSON-extraction column without a path is rejected

- **WHEN** a column declares a JSON-extraction deriver (`json-extract-string`, `json-extract-uint`,
  `json-extract-rate` or `json-array-length`) without `args.path`
- **THEN** the service fails to load the mapping with a configuration error, rather than failing every record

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
consumer that counts answered requests filters on `success`. Two failures keep a successful status: a broken stream,
which a consumer leaves out with `total_tokens IS NOT NULL` among model calls, and a failed MCP call answered `2xx`,
which a consumer leaves out with `mcp_outcome` (see "Reported MCP call is persisted"). An answered call whose upstream
reported no usage has no `total_tokens` either.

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

## ADDED Requirements

### Requirement: Reported MCP call is persisted

The service SHALL persist the MCP call the producer reports in a record's `mcp` object into `dial_usage_log`:

- `mcp_outcome` SHALL hold `mcp.outcome` and `mcp_error_code` SHALL hold `mcp.error_code`, verbatim. The service
  SHALL NOT restrict the outcome to the values the producer documents (`success`, `tool_error`, `error`), so a new
  value ingests without a mapping change.
- `mcp_method` SHALL hold `mcp.method` and `mcp_tool_call_name` SHALL hold `mcp.tool`, verbatim, as the producer
  cut them.

Both new columns are `Nullable`. A record without `mcp`, or whose `mcp` has no `outcome` or no `error_code`, SHALL
store NULL in the column and SHALL be ingested normally. The producer omits the outcome for a non-`2xx` answer, an
answer without a JSON-RPC response, an answer it cannot parse or that is larger than it reads, a record it wrote
without bodies because its log writer was behind, and alias and router records. NULL in `mcp_outcome` is therefore
the "no outcome reported" signal, and `response_status` says what happened to such a call. An `error_code` that is
not an integer SHALL be stored as NULL and counted as a coercion failure. The service SHALL NOT derive an outcome or
an error code from the response body.

When a record has an `mcp` object, `mcp_method` and `mcp_tool_call_name` SHALL be read from it alone, and the
request body SHALL NOT be read for them, so a record whose `mcp` has no `tool` stores the empty string in
`mcp_tool_call_name`. Only when a record has no `mcp` object, which a producer predating the field writes, SHALL the
two columns be derived from `request.body`: `mcp_method` from its `method`, and `mcp_tool_call_name` from its
`params.name` only when that `method` is `tools/call`, compared case-insensitively. The two columns keep their
non-nullable type, so an absent value is the empty string.

`success` SHALL stay derived from `response.status` alone. A tool call answered `200` with an `error` or
`tool_error` outcome reads `success` true, and a consumer that counts failed tool calls combines `success` with
`mcp_outcome`.

#### Scenario: A tool call that succeeds

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "success"}` and
  `response.status` `200`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search`, `mcp_outcome` `success`,
  `mcp_error_code` NULL and `success` true

#### Scenario: A tool call answered with a JSON-RPC error

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "error", "error_code":
  -32602}` and `response.status` `200`
- **THEN** the ingested row has `mcp_outcome` `error`, `mcp_error_code` -32602 and `success` true

#### Scenario: A tool error

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "tool_error"}`
- **THEN** the ingested row has `mcp_outcome` `tool_error` and `mcp_error_code` NULL

#### Scenario: A secured tool call without bodies

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search", "outcome": "success"}` and carries no
  `request.body` and no `response.body`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search` and `mcp_outcome` `success`

#### Scenario: An MCP call the origin refused

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search"}` and `response.status` `500`
- **THEN** the ingested row has `mcp_tool_call_name` `search`, `mcp_outcome` NULL, `mcp_error_code` NULL and
  `response_status` 500

#### Scenario: A method that is not a tool call

- **WHEN** a record reports `mcp` `{"method": "prompts/get", "outcome": "success"}` and a `request.body` whose
  `params.name` is `summary`
- **THEN** the ingested row has `mcp_method` `prompts/get` and an empty `mcp_tool_call_name`, because the reported
  object is read alone

#### Scenario: The reported object wins over the request body

- **WHEN** a record reports `mcp` `{"method": "tools/call", "tool": "search"}` and a `request.body` whose `method` is
  `tools/call` and whose `params.name` is `search-full-name`
- **THEN** the ingested row's `mcp_tool_call_name` is `search`

#### Scenario: A record from a producer without the field

- **WHEN** a record carries no `mcp` and a `request.body` of `{"method": "tools/call", "params": {"name":
  "search"}}`
- **THEN** the ingested row has `mcp_method` `tools/call`, `mcp_tool_call_name` `search`, and `mcp_outcome` and
  `mcp_error_code` NULL

#### Scenario: A body-derived method that is not a tool call

- **WHEN** a record carries no `mcp` and a `request.body` of `{"method": "prompts/get", "params": {"name":
  "summary"}}`
- **THEN** the ingested row has `mcp_method` `prompts/get` and an empty `mcp_tool_call_name`

#### Scenario: A record that is not an MCP call

- **WHEN** a record carries no `mcp` and a chat completions `request.body`
- **THEN** the ingested row has an empty `mcp_method`, an empty `mcp_tool_call_name`, and `mcp_outcome` and
  `mcp_error_code` NULL

#### Scenario: An outcome the producer adds later

- **WHEN** a record reports `mcp.outcome` `cancelled`
- **THEN** the ingested row's `mcp_outcome` is `cancelled`

#### Scenario: An error code that is not an integer

- **WHEN** a record reports `mcp.error_code` `"bad"`
- **THEN** the ingested row's `mcp_error_code` is NULL, the coercion failure is counted against the column, and the
  row is ingested

#### Scenario: Rows ingested before the columns existed

- **WHEN** `mcp_outcome` and `mcp_error_code` are added to a table that already holds rows
- **THEN** those rows read NULL in both until their source blobs are re-ingested
