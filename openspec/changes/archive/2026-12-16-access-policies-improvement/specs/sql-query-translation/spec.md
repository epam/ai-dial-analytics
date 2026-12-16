## MODIFIED Requirements

### Requirement: SQL is validated against the query-schema catalog

SQL statements SHALL be parsed and validated with Calcite against a schema derived from the
same catalog as `GET /v1/queries/entities` and `GET /v1/queries/entities/schema/{name}`: each
ACTIVE queryable entity is a table whose columns are the entity's flat fields (source columns
plus dotted enrichment columns). Identifier matching SHALL be case-insensitive. Enrichment
columns SHALL be addressable only as double-quoted flat identifiers (e.g.
`"deployment_ref.display_name"`, `"dial_usage_log_payload.request_body"`). Every declared field type
SHALL be included in the SQL-visible schema: fields of type `array` SHALL be typed as array columns
(element type from the catalog's `element_type`) and fields of type `object` SHALL be typed as
character columns; both are projection-only (see the respective projection requirements). The schema
SHALL be derived from the same access-filtered entity model the JSON query surface uses, so a column
the caller may not see (e.g. a sensitive column its effective read-column policy does not admit) SHALL be
absent from the
SQL-visible schema and rejected as an unknown column. References to unknown tables or columns
SHALL be rejected at validation time.

Because every seeded verbatim-content column is owned by the `dial_usage_log_payload` enrichment,
their only valid spelling on `dial_usage_log` is the double-quoted qualified one; the bare names
`request_body`, `response_body`, `assembled_response`, `jwt_claims` and `request_tags` SHALL be
rejected as unknown columns of that entity.

#### Scenario: Known entity and columns validate
- **WHEN** a client submits `SELECT request_id, "deployment_ref.display_name" FROM dial_usage_log`
- **THEN** validation succeeds and both columns resolve to the entity's flat fields

#### Scenario: Unknown column rejected
- **WHEN** a client submits `SELECT no_such_column FROM dial_usage_log`
- **THEN** translation fails with a validation error naming the unknown column, before execution

#### Scenario: An unknown bare select item is reported as an unknown column, not a self-reference
- **WHEN** a client submits `SELECT event_kind, no_such_column FROM dial_usage_log`
- **THEN** translation fails with `SQL validation error: Column 'no_such_column' not found in any table`,
  on every SQL surface, and not with the self-referencing-definition message the validator reports
  when it resolves the item against the alias derived from its own name

#### Scenario: A caller-written alias cycle is reported as an unknown column
- **WHEN** a client submits `SELECT no_b AS no_a, no_a AS no_b FROM dial_usage_log`, where neither name
  is a column of the entity
- **THEN** translation fails with `SQL validation error: Column '<name>' not found in any table`
  naming one of the two, because each reference reaches the select-alias lookup only after no table
  column matched

#### Scenario: A bare body column name is rejected
- **WHEN** a client submits `SELECT request_body FROM dial_usage_log`
- **THEN** translation fails with a validation error naming `request_body` as an unknown column,
  before execution

#### Scenario: The qualified body column name resolves
- **WHEN** a client submits `SELECT "dial_usage_log_payload.request_body" FROM dial_usage_log`
- **THEN** validation succeeds and the column resolves to the entity's flat field, emitting the grain
  join

#### Scenario: Object field visible to SQL
- **WHEN** a client submits `SELECT request_id, "dial_usage_log_payload.jwt_claims" FROM dial_usage_log`
- **THEN** validation succeeds, the column resolves to the entity's `object`-typed flat field, and the
  grain join is emitted

#### Scenario: A bare claim column name is rejected
- **WHEN** a client submits `SELECT jwt_claims FROM dial_usage_log`
- **THEN** translation fails with a validation error naming `jwt_claims` as an unknown column, before
  execution

#### Scenario: Array field visible to SQL
- **WHEN** a client submits `SELECT request_id, execution_path FROM dial_usage_log`
- **THEN** validation succeeds and `execution_path` resolves to the entity's array-typed flat field

#### Scenario: Sensitive object column stays invisible without the grant
- **WHEN** a caller who may not see sensitive columns submits a statement selecting a sensitive `object` column
- **THEN** translation fails as an unknown column, exactly as the column is hidden from schema discovery

### Requirement: Catalog metadata is queryable as INFORMATION_SCHEMA

The SQL surface SHALL expose a schema named `INFORMATION_SCHEMA` holding three relations — `TABLES`,
`COLUMNS`, and `SCHEMATA` — describing the same catalog that backs `GET /v1/queries/entities` and
`GET /v1/queries/entities/schema/{name}`, so the SQL catalog and the REST catalog cannot disagree
about which entities exist or what columns they have.

A statement whose tables are all in `INFORMATION_SCHEMA` SHALL be **executed in process** against
those rows and SHALL NOT be translated to a `StructuredQuery` or sent to ClickHouse. It SHALL support
projection, `DISTINCT`, `WHERE`, `ORDER BY`, `LIMIT`/`OFFSET`, and non-`DISTINCT` aggregates
(including `GROUP BY` and `HAVING`), evaluated with standard SQL semantics rather than a shape-matched
subset, so a client is not restricted to the exact statements one connector happens to send.

A statement the in-process evaluator cannot evaluate SHALL be rejected as a **client error** — 400
`bad_request` over REST, `INVALID_ARGUMENT` over Flight — naming the construct and the supported
shapes. It SHALL NOT surface as `500 internal_error` or gRPC `INTERNAL`. This covers a join between two
catalog relations, a subquery, a window function, `ROLLUP`/`CUBE`/`GROUPING SETS`, and any expression
the evaluator rejects at run time (`MIN`/`MAX` over a character column among them): the evaluator is
not total over the plans the validator accepts, so the boundary is enforced rather than assumed.

An aggregate call carrying `DISTINCT` SHALL be rejected rather than evaluated. This is not a shape the
evaluator merely lacks — it evaluates the call as though the `DISTINCT` were absent, so
`COUNT(DISTINCT TABLE_SCHEMA)` would answer with the total row count: a wrong number a client cannot
distinguish from the right one. `SELECT DISTINCT` on the column is unaffected and is what the rejection
message names, so the question remains answerable.

An aggregate with no `GROUP BY` SHALL return exactly one row whether or not its input is empty — `COUNT`
as 0 and every other aggregate as null — because SQL requires it and because
`SELECT COUNT(*) … WHERE TABLE_NAME = '<name>'` is the ordinary way a client asks whether an object
exists. Returning no row there reads to a JDBC-shaped client as "no data" rather than as "none". A bound
that discards the row anyway (`OFFSET 1`) SHALL keep returning nothing, and a grouped aggregate over an
empty input SHALL keep returning no rows: it has no groups to report.

Where that row cannot be produced the statement SHALL be rejected **on its shape**, so the outcome never
depends on whether a particular catalog happened to match. Three shapes qualify, all of which would
require evaluating something over the synthesized row:

- `HAVING` without `GROUP BY` — the row would have to be tested against the predicate.
- Any expression computed over a grouping-less aggregate. This is wider than arithmetic: `COUNT(*) + 1`,
  `CAST(COUNT(*) AS INTEGER)`, `COALESCE(MAX(x), 0)` and `CASE WHEN COUNT(*) > 0 THEN … END` are all
  refused, though each is admitted in its grouped form, where no row is owed. Selecting the aggregate
  itself always works, which is the form the rejection message names.
- An aggregate over a **grouping-less** aggregate, including through a derived table
  (`SELECT COUNT(n) FROM (SELECT COUNT(*) AS n FROM … WHERE <no match>) x`). The inner aggregate owes one
  row, so the outer one would have to be computed over a row the evaluator never produced — answering 0
  where 1 is correct.

  The condition is on the inner aggregate being grouping-less, not on nesting as such. `SELECT DISTINCT`
  and a bare `GROUP BY` also lower to an aggregate, and neither owes a row for an empty input, so
  `SELECT COUNT(*) FROM (SELECT DISTINCT <col> FROM …) x` SHALL be answered — it is the only way this
  surface can count distinct values, and the form the `DISTINCT`-aggregate rejection recommends.

A `DATE` or `TIMESTAMP` value produced by a catalog statement SHALL carry the same Java type, and encode
the same way, as one produced by a query against an entity. The evaluator's internal encodings (a date as
an epoch-day integer, a timestamp as epoch millis) SHALL NOT reach the Arrow writer or the JSON encoder:
the writer has no coercion for the former, so it would fail *after* the stream had started — a mid-stream
gRPC `INTERNAL` outside the client-error guarantee above — and over REST both would serialize as bare
integers where every other ADAS temporal value is an ISO string.

A statement mixing `INFORMATION_SCHEMA` relations with a data entity SHALL be rejected; this follows
from the existing rejection of joins and subqueries and introduces no new construct.

Because the rows are held in process, a metadata statement SHALL NOT be subject to the default page
limit, the maximum-limit ceiling, or the Flight concurrency gate — all of which govern ClickHouse
execution. Its result size is bounded by the catalog itself.

Rows SHALL be derived from the caller's resolved catalog model, so a column the caller's effective
read-column policy excludes — a sensitive column under the `non_sensitive` selector among them — is absent
from `INFORMATION_SCHEMA.COLUMNS` for that caller, matching its absence from discovery and from query
resolution, and an entity the caller may not read is absent from `INFORMATION_SCHEMA.TABLES` and
`INFORMATION_SCHEMA.COLUMNS` even when the caller may get it.

`INFORMATION_SCHEMA` and its relations SHALL resolve case-insensitively, quoted or unquoted, matching
the front end's existing identifier handling — `INFORMATION_SCHEMA."TABLES"`,
`information_schema.tables`, and `Information_Schema.COLUMNS` SHALL all resolve.

`TABLES` SHALL carry the columns `TABLE_CATALOG`, `TABLE_SCHEMA`, `TABLE_NAME`, `TABLE_TYPE`, in that
order, all character-typed. One row per queryable entity, with `TABLE_TYPE` `TABLE`, plus one row per
`INFORMATION_SCHEMA` relation with `TABLE_TYPE` `SYSTEM_TABLE`. `TABLE_CATALOG` SHALL be the empty
string, consistent with the empty catalog term the Flight endpoint declares — ADAS has no catalog
namespace and SHALL NOT invent a name for one.

`COLUMNS` SHALL carry the seventeen columns `TABLE_CATALOG`, `TABLE_SCHEMA`, `TABLE_NAME`,
`COLUMN_NAME`, `ORDINAL_POSITION`, `COLUMN_DEFAULT`, `IS_NULLABLE`, `DATA_TYPE`, `COLUMN_SIZE`,
`CHARACTER_MAXIMUM_LENGTH`, `CHARACTER_OCTET_LENGTH`, `NUMERIC_PRECISION`, `NUMERIC_PRECISION_RADIX`,
`NUMERIC_SCALE`, `DATETIME_PRECISION`, `INTERVAL_TYPE`, `INTERVAL_PRECISION`, in that order.
`ORDINAL_POSITION` SHALL be 1-based. `IS_NULLABLE` SHALL be `YES` for every column, which matches the
Arrow mapping — every result field is nullable — rather than being a default. `COLUMN_DEFAULT`,
`INTERVAL_TYPE`, and `INTERVAL_PRECISION` SHALL be null: ADAS has no column defaults and no interval
type. A value ADAS cannot determine SHALL be null rather than zero, so "unknown" is distinguishable
from "none".

`SCHEMATA` SHALL carry `CATALOG_NAME`, `SCHEMA_NAME`, `SCHEMA_OWNER`, `TYPE`, `IS_MUTABLE`, with one
row for the data schema and one for `INFORMATION_SCHEMA`.

`CATALOGS` and `VIEWS` SHALL NOT be provided: ADAS has no catalog namespace and no views, and an
invented catalog row would contradict the endpoint's declared empty catalog term.

`DATA_TYPE` SHALL report the type-name vocabulary Dremio-compatible clients expect, because such a
client resolves the value against a fixed table and fails the whole navigation on an unrecognised
name:

| Declared field type | `DATA_TYPE` |
|---|---|
| `string`, `uuid`, `enum`, `object`, `map` | `CHARACTER VARYING` |
| `integer` | `INTEGER` |
| `long` | `BIGINT` |
| `decimal` | `DECIMAL` |
| `boolean` | `BOOLEAN` |
| `date` | `DATE` |
| `timestamp` | `TIMESTAMP` |
| `array` | `ARRAY` |

`CHARACTER VARYING` SHALL be used rather than `VARCHAR`, and `INTEGER` rather than `INT`.

#### Scenario: Schema listing

- **WHEN** a client executes `SELECT DISTINCT TABLE_SCHEMA FROM INFORMATION_SCHEMA."TABLES" WHERE TABLE_TYPE <> 'SYSTEM_TABLE' ORDER BY TABLE_SCHEMA`
- **THEN** the result is a single row whose `TABLE_SCHEMA` is the data schema name, and no
  `INFORMATION_SCHEMA` row is included

#### Scenario: Table listing for a schema

- **WHEN** a client executes `SELECT TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA."TABLES" WHERE TABLE_SCHEMA = 'adas' AND TABLE_TYPE <> 'SYSTEM_TABLE'`
- **THEN** the result carries one row per entity listed by `GET /v1/queries/entities`, each with
  `TABLE_TYPE` `TABLE`

#### Scenario: Column listing for a table

- **WHEN** a client executes `SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = 'adas' AND TABLE_NAME = 'dial_usage_log'`
- **THEN** the result carries one row per field of that entity's flat schema, `IS_NULLABLE` is `YES`
  throughout, and every `DATA_TYPE` is one of the names in the mapping above

#### Scenario: A string column reports Dremio's type spelling

- **WHEN** a client reads `DATA_TYPE` for a `string` column
- **THEN** the value is `CHARACTER VARYING`, never `VARCHAR`

#### Scenario: Case-insensitive resolution

- **WHEN** a client executes the same query as `information_schema.tables` and as `INFORMATION_SCHEMA."TABLES"`
- **THEN** both resolve and return the same rows

#### Scenario: Metadata query does not reach ClickHouse

- **WHEN** a metadata statement is executed while ClickHouse is unavailable
- **THEN** it still succeeds

#### Scenario: Sensitive columns are hidden from COLUMNS

- **WHEN** a caller who may not see sensitive columns lists `INFORMATION_SCHEMA.COLUMNS` for an entity
  that has one
- **THEN** the sensitive column is absent, matching its absence from discovery

#### Scenario: A table the caller may get but not read is absent from the catalog relations

- **WHEN** a caller holding `TABLE_GET` but no `TABLE_READ` on an entity's source lists
  `INFORMATION_SCHEMA."TABLES"` and `INFORMATION_SCHEMA.COLUMNS`
- **THEN** neither relation carries a row for that entity, matching its absence from `GET /v1/queries/entities`

#### Scenario: Metadata query is not page-limited

- **WHEN** a metadata statement with no `LIMIT` returns more rows than the default page limit
- **THEN** every row is returned

#### Scenario: Aggregates over the catalog relations

- **WHEN** a client executes `SELECT TABLE_SCHEMA, COUNT(*) AS n FROM INFORMATION_SCHEMA.COLUMNS GROUP BY TABLE_SCHEMA`
- **THEN** one row per schema is returned with the correct count, and `COUNT` over a column that is null
  in every row returns 0 rather than the row count

#### Scenario: A DISTINCT aggregate is refused, not answered wrongly

- **WHEN** a client executes `SELECT COUNT(DISTINCT TABLE_SCHEMA) FROM INFORMATION_SCHEMA.COLUMNS`
- **THEN** the statement is rejected as a client error naming `SELECT DISTINCT` as the supported form,
  rather than returning the total row count

#### Scenario: A global aggregate matching nothing still answers

- **WHEN** a client executes `SELECT COUNT(*) AS n FROM INFORMATION_SCHEMA."TABLES" WHERE TABLE_NAME = 'no_such_table'`
- **THEN** one row is returned with `n = 0`, and the same statement under `OFFSET 1` returns no rows

#### Scenario: A temporal value encodes like a query result

- **WHEN** a client executes `SELECT DATE '2020-01-01' AS d FROM INFORMATION_SCHEMA."TABLES" LIMIT 1` over
  Flight
- **THEN** the row streams as a date, not as an epoch-day integer, and the call does not fail mid-stream

#### Scenario: An unevaluable construct is a client error

- **WHEN** a client joins two `INFORMATION_SCHEMA` relations, uses a subquery, a window function, or
  `ROLLUP` over them
- **THEN** each is rejected with 400 `bad_request` / `INVALID_ARGUMENT` naming the construct, never as
  `500 internal_error` / gRPC `INTERNAL`

### Requirement: Joins compose queryable entities

The subset SHALL accept a statement that joins two or more queryable entities with `INNER JOIN`,
`LEFT [OUTER] JOIN`, `RIGHT [OUTER] JOIN`, `FULL [OUTER] JOIN`, `CROSS JOIN`, or a comma-separated `FROM`
list. Each join operand SHALL be a queryable entity (optionally aliased), a derived table, or a CTE reference;
the same entity MAY appear more than once under distinct aliases (a self-join). Every operand SHALL be
validated against the catalog exactly as a single-entity statement is: unknown entities and unknown columns
are rejected, a `sensitive` column stays unresolvable in every operand for a caller whose effective
read-column policy on the table that owns it does not admit it, and
an operand's enrichment columns SHALL be addressable as its double-quoted flat identifiers qualified by the
operand's alias (e.g. `a."deployment_ref.display_name"`).

An `ON` condition SHALL be any predicate the subset accepts (comparisons, `IN` lists, `IS [NOT] NULL`,
boolean function calls, `AND`/`OR`/`NOT`) and, for every join kind other than `CROSS JOIN`, SHALL contain
at least one equality comparison between an expression of the left operand and an expression of the right
operand; a join whose `ON` has no such equality SHALL be rejected at translation time with an error saying
so, since the underlying engine cannot execute it. `USING (col, …)` SHALL be accepted as the equivalent
equality conjunction. A `CROSS JOIN` and a comma-joined `FROM` list SHALL be accepted without a condition.

Column references in the select list, `WHERE`, `GROUP BY`, `HAVING` and `ORDER BY` of a join SHALL be
resolved by the validator: a name that exists in more than one operand SHALL be rejected as ambiguous
unless qualified. Output column names SHALL be made unique when two projected columns would otherwise
share a name. A bare `*` SHALL expand to the concatenation of every operand's wildcard fields (the
non-heavy source columns of each entity, in operand order), and `alias.*` to that one operand's wildcard
fields; heavy and enrichment columns are never part of either expansion. This SHALL hold whatever the
operands are named: a derived-table operand the caller left unaliased SHALL be given a generated alias so
the bare star expands operand by operand as above, rather than falling back to a full-row-type expansion.

The joined result SHALL keep every other rule of the subset: `WHERE`, `GROUP BY`, `HAVING`, `DISTINCT`,
`ORDER BY` and `LIMIT`/`OFFSET` over the join behave as they do over one entity, and the projection-only
restrictions on `array`, `object` and `map` columns apply to every operand's columns alike. Every column
SHALL keep the type the catalog declares for it across an operand boundary — a join operand, a derived
table or a CTE — so the carve-outs keyed on a declared type (the map accessors over a `map` column, the
document comparisons over an `object` column, the `enum`/`string` affinity) hold for a column of an
operand exactly as they do for the same column in a single-entity statement.

An outer join (`LEFT`, `RIGHT`, `FULL`) SHALL yield **NULL** for every column of an unmatched side,
whatever the column's physical nullability — standard SQL semantics, not the engine's default-value
behaviour. Consequently, within a composite statement an enrichment column of a non-nullable type whose
enrichment row is absent also reads as NULL, whereas the same column in a single-entity statement keeps
reading as its type default (the documented behaviour of the enrichment join); this is the one place the
two statement shapes differ.

#### Scenario: Unmatched outer-join columns are NULL regardless of nullability
- **WHEN** a client submits `SELECT a.event_id, b.rate FROM dial_usage_log a LEFT JOIN rate_analytics b ON a.response_id = b.response_id` and `rate` is a non-nullable column
- **THEN** rows without a matching `rate_analytics` row carry a JSON `null` in `rate`, not `0`

#### Scenario: Inner join returns matched rows
- **WHEN** a client submits `SELECT a.project_id, b.rate FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id WHERE a.event_kind = 'chat'`
- **THEN** the statement executes and returns one row per matching pair, with columns `project_id` and `rate`

#### Scenario: Left join keeps unmatched rows
- **WHEN** a client submits `SELECT a.event_id, b.rate FROM dial_usage_log a LEFT JOIN rate_analytics b ON a.response_id = b.response_id`
- **THEN** every row of `dial_usage_log` is returned, with `rate` null where no `rate_analytics` row matches

#### Scenario: Self-join under aliases
- **WHEN** a client submits `SELECT p.event_id, c.event_id AS child FROM dial_usage_log p JOIN dial_usage_log c ON c.core_parent_span_id = p.core_span_id`
- **THEN** the statement executes and the two aliases resolve to two independent scans of the entity

#### Scenario: Join without an equality condition rejected
- **WHEN** a client submits `SELECT a.event_id FROM dial_usage_log a JOIN rate_analytics b ON a.total_tokens > b.rate`
- **THEN** translation fails with a 400 stating that a join condition must contain an equality between the two sides, and ClickHouse is not contacted

#### Scenario: Cross join accepted
- **WHEN** a client submits `SELECT count(*) FROM dial_usage_log a CROSS JOIN rate_analytics b`
- **THEN** the statement executes under the shared query budget

#### Scenario: Enrichment columns resolve per operand
- **WHEN** a client submits `SELECT a."usage_client_identity.client_session_id", b.rate FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id`
- **THEN** the enrichment is joined for operand `a` only and the column is returned under its flat name

#### Scenario: Star over a join expands each operand's wildcard fields
- **WHEN** a client submits `SELECT * FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id`
- **THEN** the result columns are `a`'s non-heavy source columns followed by `b`'s, with no heavy or enrichment column among them, and duplicate names made unique

#### Scenario: Star over a join with an unaliased derived table still omits heavy columns
- **WHEN** a client submits `SELECT * FROM dial_usage_log a JOIN (SELECT user_id FROM events) ON a.user_hash = user_id`, or its comma-joined form
- **THEN** the result columns are `a`'s non-heavy source columns followed by the derived table's, with no heavy or enrichment column among them — the same expansion the aliased spelling produces

#### Scenario: Ambiguous unqualified column rejected
- **WHEN** a client submits `SELECT response_id FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id`
- **THEN** translation fails with a 400 validation error naming the ambiguous column

#### Scenario: Map accessors read a joined operand's map column
- **WHEN** a client submits `SELECT map_value(b.attributes, 'user.email') FROM dial_usage_log a JOIN otel_spans b ON a.trace_id = b.trace_id`
- **THEN** the statement executes and returns the attribute's value, exactly as `SELECT map_value(attributes, 'user.email') FROM otel_spans` does; a `json_extract_*` call over the same column stays rejected as a `map` field on both statement shapes

#### Scenario: Sensitive columns stay hidden in every operand
- **WHEN** a caller reading the owning table under the `non_sensitive` selector references a `sensitive` column
  of either join operand
- **THEN** translation fails as for an unknown column, exactly as it does for a single-entity statement

### Requirement: Set operations combine query blocks

The subset SHALL accept a statement that combines query blocks with a set operation: `UNION ALL`,
`UNION DISTINCT`, `INTERSECT`, `INTERSECT ALL`, `INTERSECT DISTINCT`, `EXCEPT`, `EXCEPT ALL` and
`EXCEPT DISTINCT`. A branch SHALL be any query block the subset accepts — a single entity with
`WHERE`/`GROUP BY`/`HAVING`/`DISTINCT`, a join, a derived table, a CTE reference, a block carrying its own
`ORDER BY` and `LIMIT`/`OFFSET`, or a nested set operation — and a chain MAY carry any number of branches.

**The governing rule for every semantic question below is that a statement ADAS accepts SHALL mean what
ClickHouse means by the same text.** Where the SQL standard and ClickHouse disagree, ClickHouse decides;
where ADAS cannot reproduce ClickHouse's reading, the statement SHALL be rejected rather than executed
with the other one. The consequences are stated individually because each is a place a standard-SQL
reading would silently differ.

**Unqualified operators take ClickHouse's default modes.** A bare `INTERSECT` SHALL mean
`INTERSECT ALL` and a bare `EXCEPT` SHALL mean `EXCEPT ALL`, which is what ClickHouse's
`intersect_default_mode` and `except_default_mode` defaults (`ALL`) make them — **not** the `DISTINCT` the
SQL standard and Calcite read them as. A bare `UNION` SHALL be **rejected**, naming `ALL` or `DISTINCT` as
the required keyword, because ClickHouse's `union_default_mode` default is empty and ClickHouse refuses the
statement itself. The statement ADAS executes SHALL always carry the `ALL` or `DISTINCT` keyword
explicitly, so a server whose default modes were reconfigured cannot change the result of a statement ADAS
accepted. The bare `UNION` rejection is the one behaviour tied to that default rather than to the
statement: against a server configured `union_default_mode = 'ALL'` or `'DISTINCT'`, ClickHouse would
accept what ADAS refuses.

**`MINUS` SHALL be rejected**, with an error naming `EXCEPT` as the spelling to use. ClickHouse has no
`MINUS` keyword and answers a syntax error, so accepting Oracle's synonym would succeed where the same
text fails against the database.

**A trailing `ORDER BY`, `LIMIT` or `OFFSET` written after the last branch SHALL apply to that last
branch alone**, as it does in ClickHouse, and **not** to the combined result as in standard SQL. So
`SELECT a FROM t1 UNION ALL SELECT a FROM t2 ORDER BY a LIMIT 10` returns every row of `t1` followed by
the first ten of `t2` in `a` order — the same rows, in the same order, that ClickHouse returns for that
text. The last branch is the chain's **final `SELECT`**, which precedence does not move: in
`<A> UNION ALL <B> INTERSECT ALL <C> ORDER BY a LIMIT 10` the clause SHALL bound `<C>` alone, before the
intersection with `<B>` is taken — and **not** the `<B> INTERSECT ALL <C>` operation that binds tighter,
which is where a parse tree's last operand would put it. A `WITH` clause in front of the statement SHALL
NOT change this: the clause still binds to the final `SELECT` of the body, not to the combined result.
A caller wanting the combined result ordered or truncated SHALL wrap the set operation in a query
block (`SELECT * FROM (<set operation>) ORDER BY a LIMIT 10`), which means the same thing on both. The
surface's own row governance is unaffected by this and continues to bound the combined result (see
[rest-sql-endpoint](../rest-sql-endpoint/spec.md) and
[flight-sql-endpoint](../flight-sql-endpoint/spec.md)): a statement whose trailing `LIMIT` binds to a
branch has stated no bound on the combined result, so the default limit applies to it exactly as it does
to a statement with no `LIMIT` at all.

A trailing `ORDER BY` written **without** a `LIMIT` or `OFFSET` beside it SHALL sort the last branch all
the same, and SHALL NOT be discarded as an ordering of an intermediate result:
`SELECT a FROM t1 UNION ALL SELECT a FROM t2 ORDER BY a` returns every row of `t1` followed by every row
of `t2` in `a` order, which is what ClickHouse returns for that text (measured on 26.3.24:
`SELECT 5 AS x UNION ALL SELECT arrayJoin([3,1,2]) AS x ORDER BY x` returns `5, 1, 2, 3`). This is the
clause's ordinary case rather than a corner of it — a caller who wants the whole of both branches in the
last branch's order writes exactly this — and discarding the collation would change the **rows** the
statement returns and not only their order, because the combined result is then bounded by the default
limit with nothing ordering the rows that bound selects. The same holds for a branch the caller
parenthesized around an `ORDER BY` of its own with no row bound
(`(SELECT a FROM t1 ORDER BY a) UNION ALL SELECT a FROM t2`), which is one of the accepted branch shapes
listed above.

**A trailing clause that follows a closing parenthesis SHALL be rejected.** ClickHouse's grammar attaches
the clause to an unparenthesized final `SELECT`, so `<A> UNION ALL (<B>) ORDER BY a`,
`(<A> UNION ALL <B>) ORDER BY a` and `<A> UNION ALL (<B> INTERSECT ALL <C>) ORDER BY a` are each a syntax
error there; ADAS SHALL refuse all three with a message naming the wrapped spelling that works, rather
than invent a scope for text that has none. A parenthesized branch that is **not** the last one SHALL NOT
be refused: the clause still follows a bare final `SELECT`, so
`(<A> ORDER BY a LIMIT 2) UNION ALL <B> ORDER BY a LIMIT 3` executes on ClickHouse — each clause bounding
its own branch — and SHALL execute here. Where the operation is itself nested in a `FROM` item or a CTE
body, the parenthesized **first** branch is the one exception, and it is a parser limitation rather than a
rule of this surface: see "A nested block cannot open with a parenthesis and carry a trailing clause"
under "Derived tables nest query blocks".

Multiplicity SHALL follow the resolved keyword: `ALL` concatenates (`UNION ALL`), keeps the minimum
per-row multiplicity of the two sides (`INTERSECT ALL`), or subtracts the right side's multiplicity from
the left's (`EXCEPT ALL`); `DISTINCT` deduplicates the result of the operation.

**Precedence** SHALL be: `INTERSECT` binds tighter than `UNION` and `EXCEPT`, which bind equally and
associate left to right. Parentheses around a branch SHALL override it. This is both ClickHouse's
precedence and standard SQL's, so a parenthesis-free chain needs no rewriting to mean the same thing.

**Branch compatibility.** Corresponding columns SHALL be matched by position, not by name; every branch
SHALL project the same number of columns; each result column SHALL be named after the **first** branch's
column as that branch is executed, whatever the later branches call theirs. Where the first branch's item
is an unnamed expression, that name SHALL be the one the surface gives the expression — the same base name
a single-entity statement would return for it — and SHALL NOT be a planner-internal placeholder, at the
top level or nested. A branch list whose column counts differ SHALL be rejected with 400 `bad_request`
naming the mismatch, and ClickHouse SHALL NOT be contacted. Corresponding column types SHALL be unified,
and a pair this surface will not unify SHALL be rejected the same way, with a message naming the column
(by name, or by position where the statement left it unnamed) and the two branch types — including the
text-against-number pair, which the validator unifies only by casting the number to text and which SHALL
be reported as the branch mismatch it is rather than as a cast the caller never wrote. This is a narrower
rule than ClickHouse's own supertype search, and the one place the surface is deliberately stricter than
the database: rejecting a statement ClickHouse would have accepted keeps the no-divergence rule intact,
while executing it under a different unification would break it.

**Governance SHALL apply per branch and once over the result.** Every branch SHALL be validated against
the catalog exactly as a single-entity statement is — unknown entities and columns rejected, a
`sensitive` column unresolvable for a caller whose effective read-column policy on the table that owns it
does not admit it,
enrichment columns addressable as the
branch's double-quoted flat identifiers, `final` deduplication and the projection-only restrictions on
`array`, `object` and `map` columns in force. A bare `*` in a branch SHALL expand to that branch's
source's wildcard fields (its non-heavy source columns), never to heavy or enrichment columns. The
default and maximum row limits (or the Flight cap) SHALL govern the **combined** result only; a branch's
own `LIMIT` — whether the caller wrote it inside the branch or after the last one — SHALL be executed as
written, neither defaulted nor capped. The whole statement SHALL run under one set of `query.budget.*`
ceilings.

**Nesting.** A set operation SHALL be accepted wherever a query block is: as the top-level statement, as
a CTE body, as a derived table in `FROM`, as a join operand, and as the operand of `IN`, `NOT IN`,
`EXISTS`, `NOT EXISTS` or a scalar subquery — wherever such an operand may be written, a join's `ON`
predicate and a `CASE` branch included. The rules above SHALL hold at every level, so a trailing
`ORDER BY` inside a parenthesized derived table binds to that derived table's last branch, and a bare
`UNION` inside a subquery in an `ON` predicate or a `CASE` is rejected exactly as one at the top level is.

**Boundaries.** A set operation whose branches read `INFORMATION_SCHEMA` relations, and one mixing a
catalog relation with a queryable entity, SHALL be rejected — the in-process catalog evaluator has no
set-operation support. `WITH RECURSIVE` SHALL stay rejected even though its body is a `UNION ALL`.
ClickHouse's `SELECT * EXCEPT (col)` column-exclusion syntax is not this operator and SHALL be rejected
before execution, without contacting ClickHouse. It is the one rejection in this requirement whose
message does **not** name the construct: the statement parses and fails later in validation, reported
against the star rather than against the exclusion list.

A set-operation statement is a **composite** statement: it executes on every SQL surface and has no
`StructuredQuery` document (see "Composite statements execute without a structured-query document").

#### Scenario: UNION ALL concatenates two entities
- **WHEN** a client submits `SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics`
- **THEN** the statement executes and returns one row per row of either branch, under one output column `model`

#### Scenario: Bare UNION is rejected as ClickHouse rejects it
- **WHEN** a client submits `SELECT model FROM dial_usage_log UNION SELECT model FROM rate_analytics`
- **THEN** translation fails with 400 `bad_request` stating that `UNION` requires `ALL` or `DISTINCT`, and
  ClickHouse is not contacted — the same outcome ClickHouse gives the statement under its default
  `union_default_mode`

#### Scenario: UNION DISTINCT deduplicates
- **WHEN** a client submits `SELECT model FROM dial_usage_log UNION DISTINCT SELECT model FROM rate_analytics`
- **THEN** each distinct `model` appears once, and the executed statement spells `UNION DISTINCT` so the
  server's default mode cannot change the result

#### Scenario: Bare INTERSECT means ALL, not DISTINCT
- **WHEN** a client submits a set operation whose two branches each yield the same value twice, combined with a bare `INTERSECT`
- **THEN** the value appears **twice** — ClickHouse's `intersect_default_mode` default, not the standard's
  `DISTINCT` reading, which would have returned it once

#### Scenario: Bare EXCEPT means ALL, not DISTINCT
- **WHEN** a client submits a set operation whose left branch yields a value three times and whose right branch yields it once, combined with a bare `EXCEPT`
- **THEN** the value appears **twice** — `except_default_mode`'s `ALL`, where the standard's `DISTINCT`
  reading would have returned it not at all

#### Scenario: Explicit DISTINCT is honoured on INTERSECT and EXCEPT
- **WHEN** the two statements above are written `INTERSECT DISTINCT` and `EXCEPT DISTINCT`
- **THEN** the value appears once and not at all respectively — the keyword the caller wrote decides, and
  is never overridden by the default the bare spelling would have taken

#### Scenario: MINUS is rejected
- **WHEN** a client submits `SELECT model FROM dial_usage_log MINUS SELECT model FROM rate_analytics`
- **THEN** translation fails with 400 `bad_request` naming `EXCEPT` as the supported spelling, and
  ClickHouse is not contacted — ClickHouse has no `MINUS` keyword

#### Scenario: Trailing ORDER BY and LIMIT bind to the last branch
- **WHEN** a client submits `SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics ORDER BY model LIMIT 10`
- **THEN** the result is every `dial_usage_log` row followed by the first ten `rate_analytics` rows in
  `model` order — byte-for-byte what ClickHouse returns for that text — and **not** the first ten rows of
  the combined result

#### Scenario: A trailing ORDER BY with no row bound still sorts the last branch
- **WHEN** a client submits `SELECT a FROM t1 UNION ALL SELECT a FROM t2 ORDER BY a DESC`
- **THEN** the result is every row of `t1` followed by every row of `t2` in descending `a` order, as
  ClickHouse returns for that text — the collation is **not** discarded for want of a `LIMIT` beside it

#### Scenario: A trailing clause binds to the final SELECT of a mixed-precedence chain
- **WHEN** a client submits `<A> UNION ALL <B> INTERSECT ALL <C> ORDER BY a LIMIT 2`, where `<C>`'s first two rows in `a` order have no row in common with `<B>`
- **THEN** the result is `<A>`'s rows alone, because the clause bounded `<C>` and the intersection with
  `<B>` is then empty — what ClickHouse returns for that text, and not the rows that binding the clause to
  `<B> INTERSECT ALL <C>` would give

#### Scenario: A trailing clause under a WITH still binds to the last branch
- **WHEN** a client submits `WITH c AS (…) SELECT a FROM c WHERE … UNION ALL SELECT a FROM c ORDER BY a LIMIT 1`
- **THEN** the result is every row of the first branch followed by the single ordered row of the last, as
  ClickHouse returns for that text, and the statement states no bound on the combined result

#### Scenario: A trailing clause after a closing parenthesis is rejected
- **WHEN** a client submits `<A> UNION ALL (<B>) ORDER BY a`, `(<A> UNION ALL <B>) ORDER BY a` or `<A> UNION ALL (<B> INTERSECT ALL <C>) ORDER BY a`
- **THEN** each fails with 400 `bad_request` naming the last-branch reading and the
  `SELECT … FROM (<set operation>) ORDER BY …` spelling, and ClickHouse is not contacted — it answers a
  syntax error for all three

#### Scenario: A parenthesized branch before the last one keeps the clause on the last branch
- **WHEN** a client submits `(<A> ORDER BY a LIMIT 2) UNION ALL <B> ORDER BY a LIMIT 3`
- **THEN** the statement executes: `<A>` keeps its own two ordered rows and `<B>` its own three, exactly
  as ClickHouse executes that text

#### Scenario: A bare UNION in an ON predicate or a CASE is rejected
- **WHEN** a client submits a statement whose join `ON` predicate, or whose `CASE … WHEN`, carries a subquery combining branches with a bare `UNION`
- **THEN** translation fails with 400 `bad_request` stating that `UNION` requires `ALL` or `DISTINCT`, and
  ClickHouse is not contacted — it refuses a bare `UNION` in those positions as in any other

#### Scenario: Wrapping the set operation orders the combined result
- **WHEN** a client submits `SELECT model FROM (SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics) ORDER BY model LIMIT 10`
- **THEN** the ten rows are the first ten of the combined result in `model` order — the spelling that
  means the same thing to ADAS and to ClickHouse

#### Scenario: A trailing LIMIT does not bound the combined result
- **WHEN** a client submits a two-branch `UNION ALL` whose trailing `LIMIT 10` binds to the last branch, over REST
- **THEN** the combined result is bounded by the surface's default limit of 100, because the statement
  stated no bound on it — and the branch's own ten-row limit is executed as written

#### Scenario: Output names come from the first branch
- **WHEN** a client submits `SELECT model AS m FROM dial_usage_log UNION ALL SELECT model AS other FROM rate_analytics`
- **THEN** the single result column is named `m`

#### Scenario: Branch column types that do not unify are rejected
- **WHEN** a client submits a set operation whose corresponding columns this surface will not unify to a common type — `SELECT event_kind AS v FROM dial_usage_log UNION ALL SELECT total_tokens AS v FROM dial_usage_log` among them
- **THEN** translation fails with 400 `bad_request` naming the column and the incompatible types (`column
  'v'`, `string vs int64`), with no mention of a `CAST` the statement does not contain, and ClickHouse is
  not contacted, even where ClickHouse would have found a supertype of its own

#### Scenario: A nested set operation over an unnamed expression executes
- **WHEN** a client submits `SELECT * FROM (SELECT count(*) FROM dial_usage_log UNION ALL SELECT count(*) FROM dial_usage_log) t`, or the same operation as a CTE body or a subquery operand
- **THEN** the statement executes and its column is named after the expression (`count`), because the
  block above the operation references the name the branches themselves expose — the planner's own
  placeholder for an unnamed item reaches neither the database nor the response

#### Scenario: A parenthesized branch keeps its own ORDER BY and LIMIT
- **WHEN** a client submits `(SELECT model FROM dial_usage_log ORDER BY model LIMIT 5) UNION ALL (SELECT model FROM rate_analytics ORDER BY model LIMIT 5)`
- **THEN** each branch is truncated to its own five rows and the result carries up to ten rows; neither branch limit is capped or defaulted

#### Scenario: INTERSECT binds tighter than UNION
- **WHEN** a client submits `<A> UNION ALL <B> INTERSECT ALL <C>`
- **THEN** the result is `<A>` concatenated with the intersection of `<B>` and `<C>`, and the parenthesized form `(<A> UNION ALL <B>) INTERSECT ALL <C>` returns the other reading

#### Scenario: A set operation nests as a derived table
- **WHEN** a client submits `SELECT count(*) AS n FROM (SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics) t`
- **THEN** the statement executes and returns the combined row count

#### Scenario: A set operation nests as a CTE body and as a subquery
- **WHEN** a client submits a statement whose CTE body is a `UNION ALL`, or whose `IN (…)` operand is a `UNION DISTINCT`
- **THEN** both execute under the same governance as the top-level form

#### Scenario: Sensitive columns stay hidden in every branch
- **WHEN** a caller reading the owning table under the `non_sensitive` selector references a `sensitive` column
  in any branch
- **THEN** translation fails as for an unknown column, exactly as it does for a single-entity statement

#### Scenario: Star in a branch omits heavy columns
- **WHEN** a client submits `SELECT * FROM rate_analytics UNION ALL SELECT * FROM rate_analytics`
- **THEN** each branch expands to the entity's non-heavy source columns, with no heavy or enrichment column among them

#### Scenario: A set operation over catalog metadata is rejected
- **WHEN** a client submits `SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES UNION ALL SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES`, or a statement combining a catalog relation with a queryable entity
- **THEN** translation fails with 400 `bad_request` naming the unsupported construct, and neither ClickHouse nor the evaluator produces rows
