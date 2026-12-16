## RENAMED Requirements

- FROM: `### Requirement: SQL validation requires TABLE_GET on every resolved table`
- TO: `### Requirement: SQL validation requires TABLE_READ on every resolved table`

## MODIFIED Requirements

### Requirement: Execution reuses the structured-query pipeline and governance

Every REST SQL query **against queryable entities** SHALL execute through the shared SQL front end and
the same execution path as `POST /v1/queries/execute`: a single-block statement by translating to a
`StructuredQuery`, a composite statement (one that joins, reads a derived table or CTE, carries a
subquery, or combines branches with a set operation — see the sql-query-translation contract) by executing the composite plan the front end produces,
whose leaves are single-entity blocks rendered by that same path. All structured-query governance SHALL
apply unchanged: entity and field validation against the discovered catalog schema in every block, the
closed function catalog, enrichment join rules per entity, read-column policies, `final`
deduplication, the query budget, the default limit of 100, and the maximum limit of 1000 rows. The default
and maximum limit govern the **outermost** block only: a SQL `LIMIT` on the outer statement above the
maximum SHALL be rejected with HTTP 400 naming the requested limit and the maximum — never silently
clamped — and an outer statement with no `LIMIT` SHALL receive the default limit, while an inner block's
`LIMIT`/`OFFSET` is executed as written and an inner block without one is not defaulted. For a
**set-operation** statement the outermost block is the set operation's combined result, so the default and
the maximum bound the rows the branches produce together, while a branch's own `LIMIT` is an inner limit
and is executed as written. A `LIMIT` written after the last branch is a **branch** limit, not an outer
one, because that is where ClickHouse binds it (see the sql-query-translation set-operation requirement):
such a statement has stated no outer bound, so it receives the default limit rather than being governed by
the limit the caller wrote. Unsupported SQL
constructs SHALL be rejected before any ClickHouse contact, per the sql-query-translation contract.

A statement against `INFORMATION_SCHEMA` is the one exception, and it is scoped deliberately: it never
reaches ClickHouse, so none of the governance above has anything to govern. See "Catalog metadata
statements execute over REST" for what does apply. Every other statement — including one that only
looks like metadata, such as a `SELECT` over an entity named after a catalog relation — takes the path
above.

#### Scenario: Same rows as the DSL endpoint

- **WHEN** the same logical query is issued as SQL via `POST /v1/queries/execute-sql` and as a
  structured query via `POST /v1/queries/execute`
- **THEN** both return the same rows and values in the same JSON encoding

#### Scenario: Limit above the maximum rejected

- **WHEN** a client posts `{ "sql": "SELECT request_id FROM dial_usage_log LIMIT 50000" }`
- **THEN** the response is HTTP 400 with a message naming the requested limit and the 1000-row
  maximum, and no rows are returned

#### Scenario: Unsupported construct rejected before execution

- **WHEN** a client posts SQL containing a construct outside the supported subset (e.g. a correlated
  subquery or `WITH RECURSIVE`)
- **THEN** the response is HTTP 400 identifying the unsupported construct, and ClickHouse is
  not contacted

#### Scenario: Set-operation statement executes under the outer governance

- **WHEN** a client posts `{ "sql": "SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics" }`
- **THEN** the response is HTTP 200 with `{"rows": [...]}` bounded by the default limit of 100 counted
  over the combined result, and the statement ran under the same `final` and `query.budget.*` settings as
  a single-entity statement

#### Scenario: A branch limit is not governed

- **WHEN** a client posts `{ "sql": "(SELECT event_id FROM dial_usage_log LIMIT 5000) UNION ALL (SELECT response_id FROM rate_analytics LIMIT 5000)" }`
- **THEN** the response is HTTP 200 — each branch `LIMIT 5000` is executed as written, and only the
  combined result is subject to the 1000-row maximum

#### Scenario: A limit after the last branch is a branch limit

- **WHEN** a client posts `{ "sql": "SELECT event_id FROM dial_usage_log UNION ALL SELECT response_id FROM rate_analytics LIMIT 5000" }`
- **THEN** the response is HTTP 200 and **not** the over-maximum rejection: the `LIMIT 5000` binds to the
  last branch, as it does in ClickHouse, so the statement states no outer bound and the combined result
  takes the default limit of 100

#### Scenario: Composite statement executes under the outer governance

- **WHEN** a client posts `{ "sql": "SELECT a.project_id, count(*) AS n FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id GROUP BY a.project_id" }`
- **THEN** the response is HTTP 200 with `{"rows": [...]}` bounded by the default limit of 100, and the
  statement ran under the same `final` and `query.budget.*` settings as a single-entity statement

#### Scenario: Inner limit is not governed

- **WHEN** a client posts `{ "sql": "SELECT count(*) FROM (SELECT event_id FROM dial_usage_log LIMIT 5000) t" }`
- **THEN** the response is HTTP 200 — the inner `LIMIT 5000` is executed as written and only the outer
  result is subject to the 1000-row maximum

### Requirement: Security inherits the /v1 policy

The endpoint SHALL be protected exactly as other `/v1/**` read endpoints: when
`security.mode=oidc`, the caller must authenticate (Bearer token or `Api-Key`) and carry
`TABLE_READ` on every table the statement resolves, for `execute-sql` and `validate-sql` alike, `TABLE_GET`
opening neither — failures yield 401 for an absent credential, and an unresolvable relation rather than
`403` for a table below the bar, in the `ErrorView` shape; when
`security.mode=none`, the endpoint is open. No endpoint-specific rules SHALL be added.

#### Scenario: Unauthenticated caller rejected in oidc mode

- **WHEN** `security.mode=oidc` and a client posts to `/v1/queries/execute-sql` without
  credentials
- **THEN** the response is HTTP 401 `unauthorized`

#### Scenario: Open in none mode

- **WHEN** `security.mode=none`
- **THEN** the endpoint accepts requests without credentials

### Requirement: Validation resolves against the caller's own column visibility

`POST /v1/queries/validate-sql` SHALL resolve entities and fields through the same catalog path as
execution, with the same effective read-column policies (see
[table-access-control](../table-access-control/spec.md), "Column visibility by caller role"), so a column that
policy does not admit, a `sensitive` column under the `non_sensitive` selector included, is absent from the caller's
model and SHALL be reported as an
unresolvable column rather than confirmed to exist. This is the same answer `execute-sql` gives that
caller, and it is required: a validator that resolved names the caller cannot query would disclose the
column's existence. A column the policy admits SHALL resolve with no further clearance, whether or not it is
classified sensitive, as it does for `execute-sql`.

#### Scenario: A sensitive column does not resolve for a read-only admin

- **WHEN** a caller holding the `READ_ONLY_ADMIN` bundle, which carries the `non_sensitive` selector, and no entry on
  the table posts a statement naming a
  `sensitive` column to `/v1/queries/validate-sql`
- **THEN** the response is `200` with `valid` false and an unresolvable-column issue — not a `403`, and
  not a valid verdict

#### Scenario: An admitted sensitive column resolves

- **GIVEN** a caller whose only governing role on a source carries `read` and `columns` `["project_id", "user_email"]`,
  `user_email` being classified `sensitive`
- **WHEN** it posts `SELECT project_id, user_email FROM <source>` to `/v1/queries/validate-sql`
- **THEN** the response is `200` with `valid` true, and `/v1/queries/execute-sql` accepts the same statement

#### Scenario: Security inherits the /v1 policy

- **WHEN** `security.mode=oidc` and a client posts to `/v1/queries/validate-sql` without credentials
- **THEN** the response is `401`, and with `TABLE_READ` on every resolved table the request is served —
  no
  endpoint-specific rule applies

### Requirement: SQL validation requires TABLE_READ on every resolved table

`POST /v1/queries/validate-sql` SHALL require `TABLE_READ` — held globally or granted on the table — on every table
the statement resolves, including each enrichment the flattened entity reads, whose `TABLE_READ` is its source's,
matching `execute-sql` and the translation endpoints. `TABLE_GET`, held alone or implied by `TABLE_MODIFY`, SHALL NOT
authorize validation. Validation resolves the statement against the catalog model and never contacts ClickHouse,
but query metadata belongs to the query family: a verdict says which entities and fields a query may reference, so it
resolves at the bar execution uses, and a statement reported valid is one the same caller's `execute-sql` does not
refuse for want of a privilege.

A table the caller lacks `TABLE_READ` on SHALL be absent from the model it validates against, so the
statement is reported as naming an unresolvable relation through this endpoint's ordinary `200` diagnostic
shape rather than as an authorization failure. Columns SHALL resolve exactly as the caller's effective read-column
policies admit them (see "Validation resolves against the caller's own column visibility"): a statement referencing a
column the policy excludes SHALL be reported as naming
an unresolvable column, and a column the policy admits SHALL resolve with no further clearance.

#### Scenario: Validation needs only schema visibility

- **GIVEN** a table whose `get` list contains the caller's provider role and whose `read` list does not
- **WHEN** the caller validates a statement selecting from that entity
- **THEN** the response is `200` with `valid` false and an issue reporting the relation as unresolvable
- **AND WHEN** the caller posts the same statement to `/v1/queries/execute-sql`
- **THEN** the response reports an unknown relation

#### Scenario: A table below the bar is unresolvable, not forbidden

- **WHEN** the caller validates a statement naming a table it holds no `TABLE_READ` on, whatever management
  privilege it holds there
- **THEN** the response is `200` reporting the relation as unresolvable, and does not reveal that the
  table exists

#### Scenario: Read without management get validates

- **GIVEN** a table on which the caller's provider role's entry carries `privileges` `["read"]` and `columns`
  `{"selector": "all"}`, the caller holding no global privilege
- **WHEN** the caller validates a statement selecting the table's columns
- **THEN** the response is `200` with `valid` true, ClickHouse is not contacted, and `/v1/queries/execute-sql` accepts
  the same statement

