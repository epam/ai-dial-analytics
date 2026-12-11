# Spec Delta

## ADDED Requirements

### Requirement: The seeded API key columns

The catalog SHALL describe `api_key_id` (display name `API key`) and `api_key_uid` (display name `API key uid`), placed
after the columns seeded before them: each a nullable `string`, sensitive, not heavy, with tag `principal`. The
descriptions SHALL say when each is set and when it is NULL, and that a key deleted and created again under the same
name keeps its `api_key_id` but gets a new `api_key_uid`.

#### Scenario: The columns are reported with their metadata

- **WHEN** a caller holding `TABLE_SENSITIVE` reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** `api_key_id` is listed with type `string`, `nullable` true, tag `principal`, `sensitive` true, `heavy` false
  and display name `API key`, and `api_key_uid` with the same metadata and display name `API key uid`

#### Scenario: The descriptions explain the values

- **WHEN** a caller holding `TABLE_SENSITIVE` reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** the `api_key_id` description says it is the id of the API key that started the call chain, set on every
  row of such a chain whatever the spending-limits mode, and NULL for a token caller, for a producer config-file key
  that declares no id, on rows from a producer without the field, and on rows ingested before the column existed
- **AND** the `api_key_uid` description says it is set only for a key managed through the producer's API, that an
  update keeps it and a delete and new create under the same name gives a new one, and that it is NULL for a
  config-file key, whenever `api_key_id` is NULL, and on rows ingested before the column existed

#### Scenario: Discovery groups the columns under their tag

- **WHEN** a caller holding `TABLE_SENSITIVE` reads the schema of entity `dial_usage_log` from `/v1/queries`
- **THEN** `api_key_id` and `api_key_uid` are listed under tag `principal` with `project_id` and `user_hash`

### Requirement: The seeded router pick columns

The catalog SHALL describe `selection_router` (a nullable `string`, display name `Router`) and `selection_attempt` (a
nullable `long`, display name `Router attempt`), placed after the API key columns: each not sensitive, not heavy,
with tag `deployment`. The descriptions SHALL say which row carries them and what an attempt above `1` means.

#### Scenario: The columns are reported with their metadata

- **WHEN** a caller reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** `selection_router` is listed with type `string`, `nullable` true, tag `deployment`, `sensitive` false,
  `heavy` false and display name `Router`, and `selection_attempt` with type `long`, `nullable` true, tag
  `deployment`, `sensitive` false, `heavy` false and display name `Router attempt`

#### Scenario: The descriptions explain the values

- **WHEN** a caller reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** the `selection_router` description says it names the router that decided the request and is set only on
  the row of the deployment that served it, NULL on the router's own row, on rows below the serving one, under a
  router in `proxy` mode and on rows ingested before the column existed
- **AND** the `selection_attempt` description says it counts the candidates tried up to and including the one that
  served, so `1` is the router's first pick and a higher number means a fallback served the request

### Requirement: The seeded cache writes per TTL column

The catalog SHALL describe `cache_creation_tokens_by_ttl`, placed after the router pick columns: type `object`, not
nullable, not sensitive, not heavy, tag `token-usage`, display name `Cache creation tokens by TTL`. The description
SHALL say how to read a TTL's count and what `{}` means.

#### Scenario: The column is reported with its metadata

- **WHEN** a caller reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** `cache_creation_tokens_by_ttl` is listed with type `object`, `nullable` false, tag `token-usage`,
  `sensitive` false, `heavy` false and display name `Cache creation tokens by TTL`

#### Scenario: The description explains the value

- **WHEN** a caller reads `GET /v1/tables/dial_usage_log` after the migrations run
- **THEN** the description says it maps each cache TTL to the tokens written with it, as the producer split and priced
  them, that it is read with `json_extract_long(cache_creation_tokens_by_ttl, '<ttl>')`, that its counts sum to at
  most `cache_creation_tokens` and the rest was priced without a TTL, and that `{}` means no split was reported,
  which includes rows from a producer without the field and rows ingested before the column existed

#### Scenario: Discovery groups the column under its tag

- **WHEN** a caller reads the schema of entity `dial_usage_log` from `/v1/queries`
- **THEN** `cache_creation_tokens_by_ttl` is listed under tag `token-usage` with `cache_creation_tokens`

## MODIFIED Requirements

### Requirement: Seeded column nullability matches the physical table

The catalog's `nullable` flag on a built-in table SHALL agree with the column's physical
ClickHouse type: a column materialized as `Nullable(T)` SHALL be seeded `nullable = true`, and one
materialized as a bare `T` SHALL be seeded `nullable = false`.

The `dial_usage_log` seed SHALL therefore record as nullable exactly the columns its DDL declares
`Nullable(...)`: `core_parent_span_id`, `parent_deployment`, `response_upstream_uri`, `prompt_tokens`,
`completion_tokens`, `total_tokens`, `cached_prompt_tokens`, `cache_creation_tokens`, `total_price`,
`deployment_price`, `route_name`, `route_type`, `spending_limits_mode`, `budget_cost_object`,
`budget_outcome`, `budget_policy`, `budget_assignment`, `root_deployment`, `response_upstream_id`,
`mcp_outcome`, `mcp_error_code`, `cost_object_id`, `cost_object_source`, `api_key_id`, `api_key_uid`,
`selection_router`, and `selection_attempt`. `cache_creation_tokens_by_ttl` is a `JSON` column, which ClickHouse cannot
make `Nullable`, and SHALL be seeded `nullable = false`.

The `dial_usage_log_payload` seed SHALL record all three of its columns as nullable — they are
`Nullable(String)`, so that "the producer sent nothing" stays distinguishable from "the producer sent
empty". Their nullability is also what makes them readable by a pipeline through the grain join, which
a non-nullable enrichment column is not.

The agreement holds against the table's *current* physical type, not the type it was created with: when
a migration changes a column's nullability, a paired catalog update SHALL follow it in the same change,
so the two never disagree between releases. Moving a column's catalog row between tables SHALL likewise
preserve the flag, since the physical type it describes is unchanged.

The agreement is a requirement rather than a data detail because two independent consumers read the flag
and neither can detect that it is wrong:

- **Discovery publishes it.** A consumer told a column cannot be null, which then returns null, holds a
  schema its own data contradicts.
- **Governance reasons from it.** A rule that decides anything from a column's nullability — such as the
  aggregate pipeline's requirement that a nullable measure land in a nullable target column, or the
  enrichment-read rule that refuses a non-nullable enrichment column — is inert on precisely the
  columns that need it if the catalog understates nullability. That is the quiet direction of the
  error: nothing is rejected, and nothing reports that nothing was checked.

The flag defaults to `FALSE`, so a column seeded without an explicit value claims non-nullability it may
not have. A seed SHALL therefore set it from the DDL rather than relying on the default.

Nullability is fixed at DDL, so aligning the catalog SHALL be a `column_mapping` update only and SHALL
NOT materialize as an `ALTER`. This is the same shape as the seeded `sensitive` flag, and unlike it, the
value is not an operator's to choose — the physical column decides it.

#### Scenario: The seeded flag agrees with the physical column

- **WHEN** the catalog is read after the table-catalog migrations run
- **THEN** `dial_usage_log` reports `total_tokens`, `total_price` and the other physically-`Nullable`
  columns with `nullable: true`, and its non-nullable columns with `nullable: false`

#### Scenario: The moved body columns keep their nullability

- **WHEN** the catalog is read after the payload-split migrations run
- **THEN** `dial_usage_log_payload` reports all three of its columns with `nullable: true`, and
  `dial_usage_log` reports none of them at all

#### Scenario: A column made nullable by a later migration

- **WHEN** a ClickHouse migration changes a `dial_usage_log` column from `T` to `Nullable(T)`
- **THEN** the catalog reports that column as `nullable: true` once the catalog migrations of the same
  release have run, without any `ALTER` being issued from the catalog side

#### Scenario: Columns added nullable by a later migration are seeded nullable

- **WHEN** the catalog is read after the migrations that add `route_name` and `route_type` run
- **THEN** `dial_usage_log` reports both columns with `nullable: true`, matching their
  `LowCardinality(Nullable(String))` physical type

#### Scenario: Spending-limit columns are seeded nullable

- **WHEN** the catalog is read after the migrations that add `spending_limits_mode`, `budget_cost_object`,
  `budget_outcome`, `budget_policy` and `budget_assignment` run
- **THEN** `dial_usage_log` reports the five columns with `nullable: true`, matching their `Nullable(String)`
  physical type (`LowCardinality` on all but `budget_assignment`)

#### Scenario: The root-deployment column is seeded nullable

- **WHEN** the catalog is read after the migrations that add `root_deployment` run
- **THEN** `dial_usage_log` reports `root_deployment` with `nullable: true` and type `string` under tag
  `deployment`, matching its `LowCardinality(Nullable(String))` physical type, with `sensitive: false`,
  `heavy: false` and display name `Root deployment`

#### Scenario: The upstream id column is seeded nullable

- **WHEN** the catalog is read after the migrations that add `response_upstream_id` run
- **THEN** `dial_usage_log` reports it with `nullable: true`, matching its `LowCardinality(Nullable(String))`
  physical type

#### Scenario: The MCP outcome columns are seeded nullable

- **WHEN** the catalog is read after the migrations that add `mcp_outcome` and `mcp_error_code` run
- **THEN** `dial_usage_log` reports both with `nullable: true`, matching their `LowCardinality(Nullable(String))` and
  `Nullable(Int64)` physical types, and still reports `mcp_method` and `mcp_tool_call_name` with `nullable: false`

#### Scenario: The cost object columns are seeded nullable

- **WHEN** the catalog is read after the migrations that add `cost_object_id` and `cost_object_source` run
- **THEN** `dial_usage_log` reports both with `nullable: true`, matching their `LowCardinality(Nullable(String))`
  physical type

#### Scenario: The API key, router pick and cache TTL columns are seeded with their physical nullability

- **WHEN** the catalog is read after the migrations that add `api_key_id`, `api_key_uid`, `selection_router`,
  `selection_attempt` and `cache_creation_tokens_by_ttl` run
- **THEN** `dial_usage_log` reports `api_key_id`, `api_key_uid` and `selection_router` with `nullable: true`, matching
  their `LowCardinality(Nullable(String))` physical type, `selection_attempt` with `nullable: true`, matching its
  `Nullable(Int64)` physical type, and `cache_creation_tokens_by_ttl` with `nullable: false`, matching its `JSON`
  physical type

#### Scenario: A governance rule keyed on nullability sees the true value

- **WHEN** an aggregate pipeline declares a `sum` over `dial_usage_log.total_tokens` into a non-nullable
  target column
- **THEN** it is rejected, because the catalog reports the input column as nullable — the refusal the
  rule exists for, which an understated flag would have skipped silently


### Requirement: Seeded column sensitivity on the built-in source tables

The catalog migrations SHALL seed the `sensitive` flag on the built-in tables so that columns
carrying caller identity or raw user content are restricted to a caller holding the clearance
`TABLE_SENSITIVE` on the table that owns them, globally or granted on that table, alongside the verb
it uses. The restriction applies by
default (see the `authentication` capability's "Sensitive column authorization" for the enforcement
rule). The seeded sensitive set SHALL be `dial_usage_log_payload.jwt_claims`,
`dial_usage_log_payload.request_tags`, `dial_usage_log_payload.request_body`,
`dial_usage_log_payload.response_body`, `dial_usage_log_payload.assembled_response`,
`dial_usage_log_payload.request_cache_control`, `dial_usage_log.budget_policy`, `dial_usage_log.budget_assignment`,
`dial_usage_log.budget_cost_object`, `dial_usage_log.cost_object_id`, `dial_usage_log.api_key_id`,
`dial_usage_log.api_key_uid`, and `rate_analytics.comment`. Every other seeded column SHALL default to
`sensitive = false`.

`budget_policy` and `budget_assignment` SHALL be seeded sensitive because they store paths an administrator
chooses in DIAL Core's budget configuration. Nothing stops such a path from naming a user, for example a per-user
assignment at `project-a/jane.doe@example.com`, and a path that does would link `user_hash` back to a person. As
with `request_tags`, they are classified by what they can store, not by their intended role.

`cost_object_id` and `budget_cost_object` SHALL be seeded sensitive on the same grounds. Both hold the cost object
the producer resolved for the caller, and where the identity provider sets no `costObjectPath` that is the name the
root request's `X-DIAL-COST-OBJECT` or `X-DIAL-BUDGET` header gives: any single path element the caller chooses,
`jane.doe@example.com` included, which the producer does not check against the caller. `cost_object_id` is set on
every row, and `budget_cost_object` on every model row whose limits were checked, so leaving either visible would let
a reader without the clearance tie `user_hash` to a person. `project_id` SHALL stay visible: it never holds a
header-named value, only the API key's project or the token's claim at the `costObjectPath` an operator configured,
which the two cost object columns also hold for such a caller.
`spending_limits_mode`, `budget_outcome` and `cost_object_source` SHALL stay visible: each holds a value the producer
picks from its own fixed set (a mode, an outcome, or the place the cost object was taken from), never text a caller
or an identity provider supplies; a value outside that set is stored as reported, but it still comes from the
producer.

`api_key_id` SHALL be seeded sensitive because it stores the name an administrator gave the API key, and nothing
stops that name from naming a person, for example `keys/platform/jane-doe-laptop`; like `budget_policy`, it is
classified by what it can store. `api_key_uid` SHALL be seeded sensitive with it: the producer derives the uid
deterministically from the key's id and the key's creation time, so a reader without the clearance who can guess the
name and the time can link the uid back to the key. `selection_router` SHALL stay visible: it names a deployment,
which `deployment` names on every row.

`request_cache_control` SHALL be seeded sensitive on the same grounds as `request_body`: under
`sync.request-body-mode=delta` it holds part of that body's content, the cache markers taken out of its history,
so storing a request in parts SHALL NOT relax its sensitivity.

All six SHALL carry the flag on `dial_usage_log_payload` because that is where they are stored;
re-homing them SHALL NOT relax it. `rate_analytics.comment`, `dial_usage_log.budget_policy`,
`dial_usage_log.budget_assignment`, `dial_usage_log.budget_cost_object`, `dial_usage_log.cost_object_id`,
`dial_usage_log.api_key_id` and `dial_usage_log.api_key_uid` SHALL therefore be the only sensitive SOURCE columns in
the seeded catalog — which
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

Sensitivity is catalog metadata, not an immutable property: a caller holding `TABLE_MODIFY` and
`TABLE_SENSITIVE` on the table MAY change a column's flag via `PATCH /v1/tables/{name}/schema`, and the
catalog row is thereafter authoritative.
Seeding is applied by a `column_mapping` update only — the flag is never part of the ClickHouse DDL, so
no seeding change materializes as an `ALTER`. The seeded tables are the exception in practice: all
three are `system`, so every modifying `/v1/tables` operation on them is refused and their seeded flags
are changed only by a further migration.

#### Scenario: Seeded sensitivity is present after migration

- **WHEN** the catalog is read after the table-catalog migrations run
- **THEN** `dial_usage_log` reports `jwt_claims` and `request_tags` with `sensitive: true` and
  `user_hash` with `sensitive: false`, `dial_usage_log_payload` reports all six of its exposed columns with
  `sensitive: true`, and `rate_analytics` reports `comment` with `sensitive: true`

#### Scenario: Budget paths and the budget cost object are seeded sensitive

- **WHEN** the catalog is read after the catalog migrations run
- **THEN** `dial_usage_log` reports `budget_policy`, `budget_assignment` and `budget_cost_object` with
  `sensitive: true`, and `spending_limits_mode` and `budget_outcome` with `sensitive: false`
- **AND WHEN** a caller without `TABLE_SENSITIVE` on `dial_usage_log` reads its schema
- **THEN** `budget_policy`, `budget_assignment` and `budget_cost_object` are absent, and the other two are listed

#### Scenario: The cost object id is seeded sensitive and its source visible

- **WHEN** the catalog is read after the migration that registers the cost object columns runs
- **THEN** `dial_usage_log` reports `cost_object_id` with `sensitive: true` and `cost_object_source` with
  `sensitive: false`
- **AND WHEN** a caller without `TABLE_SENSITIVE` on `dial_usage_log` reads its schema
- **THEN** `cost_object_id` is absent and `cost_object_source` is listed

#### Scenario: A header-named cost object is hidden from a reader without the clearance

- **GIVEN** a row whose producer reported the cost object `jane.doe@example.com` with source `header`, as both its
  `cost_object_id` and its `budget_cost_object`
- **WHEN** a caller holding `TABLE_READ` but not `TABLE_SENSITIVE` on `dial_usage_log` queries `user_hash` with
  `cost_object_id` or `budget_cost_object`
- **THEN** the query is rejected as naming an unknown field, and neither column reveals the cost object

#### Scenario: The API key columns are seeded sensitive and the router pick visible

- **WHEN** the catalog is read after the migrations that register the API key and router pick columns run
- **THEN** `dial_usage_log` reports `api_key_id` and `api_key_uid` with `sensitive: true`, and `selection_router`,
  `selection_attempt` and `cache_creation_tokens_by_ttl` with `sensitive: false`
- **AND WHEN** a caller holding `TABLE_READ` but not `TABLE_SENSITIVE` on `dial_usage_log` queries `user_hash` with
  `api_key_id`
- **THEN** the query is rejected as naming an unknown field, and the schema it reads lists neither `api_key_id` nor
  `api_key_uid`

#### Scenario: Management responses expose the seeded flag unfiltered

- **WHEN** a caller holding `TABLE_GET` and `TABLE_SENSITIVE` reads `GET /v1/tables/dial_usage_log_payload`
- **THEN** the response lists `request_tags` with `sensitive: true`
- **AND WHEN** a caller holding `TABLE_GET` but not `TABLE_SENSITIVE` reads the same table
- **THEN** `request_tags` is absent from its `columns`

#### Scenario: A seeded sensitive column can be unrestricted by an operator

- **WHEN** a caller holding `TABLE_MODIFY` and `TABLE_SENSITIVE` sends `PATCH /v1/tables/{name}/schema` with
  `{"update":[{"name":"<column>","sensitive":false}]}` for a **non-`system`** table whose column was
  flagged sensitive
- **THEN** the request succeeds without any ClickHouse `ALTER`, and the column is thereafter visible to
  unentitled callers on the query surface — while the same request against a seeded `system`
  table is refused with HTTP 409

#### Scenario: A non-admin caller sees no spelling of a body column

- **WHEN** a caller without `TABLE_SENSITIVE` on the owning table reads
  `GET /v1/queries/entities/schema/dial_usage_log` and
  then queries `"dial_usage_log_payload.request_body"`
- **THEN** the schema carries no body column, and the query is rejected as an unknown field without
  revealing that the column exists

