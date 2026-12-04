## MODIFIED Requirements

### Requirement: Computed fields are projection-only and completed after the statement runs

A **computed field** SHALL be usable in a structured query only as a **plain row-mode projection**: a `select` entry
that is the bare field, with or without `as`. The computed fields are `dial_usage_log_payload.request_body_full` and
`dial_usage_log_payload.request_body_rebuild` (see the data-sync capability, "A rebuilt request body is readable beside
the stored one"). Their value SHALL be completed by ADAS after the statement has run — on a streamed result,
after each group of rows it reads has been read, while the row statement stays open (see the flight-sql-endpoint
capability, "Flight streams the completed value of a computed field", for a streamed Flight result, and the
query-csv-export capability, "CSV cells of a computed field carry its completed value", for a streamed CSV export) — so the statement itself never computes it.
A streamed group ends at its row bound or once its rows are estimated at `query.stream.group-max-bytes` (8 MiB by
default), and can be larger than that estimate (see the two capabilities above); because a rebuilt body does not exist
when its row is read, a stream projecting `request_body_full` SHALL count each row as no less than the average
completed row last measured and SHALL hold up to `query.stream.rebuilt-group-start-rows` rows (16 by default) in a
group until that average has been measured, which a stream projecting `request_body_rebuild` alone SHALL NOT do.

Any other use SHALL be rejected before ClickHouse is contacted, with HTTP 400, `error` `bad_request`, and a message
naming the field and stating that it is projection-only and can only be selected. Rejected uses SHALL include: a
`filter` operand of any operator, `is_null` included; a `sort` key, directly or through the output name of a
`select` entry that reads one; a `group_by` key; a `having` operand; an argument of any function, aggregate, `case`
branch, lambda, window or `array_join`; any use in an `aggregate`-mode query; a `distinct` query; and a reference
from a scalar subquery or `in` subquery. A rejected query SHALL be rejected whatever else it projects.

Beneath these refusals, every statement the service runs SHALL render a computed field's statement-side stand-in
only as a top-level `select` entry the completion replaces, and nowhere in an `INSERT ... SELECT`; a statement in which
it renders anywhere else — a filter, sort, group key, window, join condition, derived table or subquery — SHALL fail
as an internal error before it is sent, rather than compute over the stand-in.

A projected computed field SHALL appear in the response under its output name, in its `select` position, with the
type discovery reports for it (`string` for `request_body_full`, `enum` serialized as its string value for
`request_body_rebuild`), and the response SHALL carry no other column on its account. An output name beginning with
`__adas_` SHALL be rejected with HTTP 400 `bad_request` when the query projects a computed field.

Both computed fields SHALL count as heavy enrichment columns for late materialization (see "Projection-only
enrichment columns are fetched for the returned page only"): a block projecting one is late-materialized under the
same conditions, and the rebuild runs for the returned page's rows only. The `include_total` count SHALL NOT compute
either field. A query that projects neither field SHALL render, execute and return exactly as it does without this
requirement.

The completed values are the frontend hop inspector's contract: a row read with `filter` on `trace_id`,
`core_span_id` and `request_time`, `limit 1`, and a `select` naming both fields SHALL return the whole request as
JSON text in `dial_usage_log_payload.request_body_full` and its status in
`dial_usage_log_payload.request_body_rebuild`; a client SHALL treat `partial` as "this is the stored delta, not the
whole request".

#### Scenario: A hop is read back whole

- **WHEN** `POST /v1/queries/execute` selects `trace_id`, `dial_usage_log_payload.request_body_full` and
  `dial_usage_log_payload.request_body_rebuild` from `dial_usage_log`, filtering `trace_id = "trace-0001"`,
  `core_span_id = "span-0003"` and a `request_time` range, with `limit 1`
- **THEN** the row carries the rebuilt request as a JSON string and `"rebuilt"`, and the response's columns are
  exactly the three selected

#### Scenario: An alias is a plain projection

- **WHEN** a query selects `{"field": "dial_usage_log_payload.request_body_full", "as": "body"}`
- **THEN** the row carries the completed value under `body`

#### Scenario: Filtering on a computed field is refused

- **WHEN** a query filters `dial_usage_log_payload.request_body_rebuild = "partial"`
- **THEN** the request is rejected with HTTP 400 `bad_request` naming the field and the projection-only restriction,
  and no ClickHouse query is issued

#### Scenario: An expression over a computed field is refused

- **WHEN** a query selects `json_extract_string(dial_usage_log_payload.request_body_full, "model")`
- **THEN** the request is rejected with HTTP 400 `bad_request` naming the field

#### Scenario: Sorting by a computed field's output name is refused

- **WHEN** a query selects `dial_usage_log_payload.request_body_full` as `body` and sorts by `body`
- **THEN** the request is rejected with HTTP 400 `bad_request`

#### Scenario: Aggregate mode is refused

- **WHEN** an `aggregate`-mode query groups by or measures a computed field
- **THEN** the request is rejected with HTTP 400 `bad_request`

#### Scenario: A late-materialized page rebuilds its own rows only

- **WHEN** a row-mode query selects `dial_usage_log_payload.request_body_full`, filters a `request_time` window
  holding many delta rows, and pages `limit 10`
- **THEN** the statement is late-materialized, and the rebuild statements look up chains for the ten returned rows
  only

#### Scenario: A query without the fields is unchanged

- **WHEN** a query selects `dial_usage_log_payload.request_body` and no computed field
- **THEN** its rendered SQL and its rows are those it returned before this requirement, and no rebuild statement is
  issued

#### Scenario: A streamed Flight result completes each group before sending it

- **WHEN** a streamed Flight result projects `dial_usage_log_payload.request_body_full` over rows spanning several
  groups
- **THEN** every group reaches the client with its computed values already completed, and no statement renders the
  field anywhere but as a top-level `select` stand-in

#### Scenario: A streamed CSV export completes each group before writing it

- **WHEN** a CSV export in streaming mode projects `dial_usage_log_payload.request_body_full` over rows spanning
  several groups
- **THEN** every group's records are written with their computed values already completed, and no statement renders
  the field anywhere but as a top-level `select` stand-in

### Requirement: Caller values in a query resolve per execution

Each caller value SHALL be replaced by the executing caller's own value, inlined as an escaped string literal, on
every execution of a query: `POST /v1/queries/execute`, `POST /v1/queries/execute-csv`, and every SQL surface whose
statement holds a caller value (see [sql-query-translation](../sql-query-translation/spec.md), "Caller values in SQL").
It SHALL be resolved from the identity of the request being served and SHALL NOT be cached across requests, so the
same query body run by two callers returns each its own rows.

A caller value SHALL be **unknown** when the caller has none, when it is blank, or when it is longer than 512 bytes,
the same bounds that apply to a row policy. A comparison with an unknown caller value SHALL evaluate as SQL `NULL`
does in a predicate: it SHALL match no row, its negation SHALL match no row, and a disjunction SHALL still match
through another branch that is true. An unknown value SHALL NOT be rendered as an empty string or any other constant,
because rows written for callers without that identity store an empty value. A query whose caller value is unknown
SHALL succeed, returning the rows for which its filter, with each such comparison evaluated as `NULL`, is true; for a
filter that is only the comparison, that is none.

#### Scenario: Two callers run the same body

- **WHEN** callers with user hashes `aaaa…01` and `aaaa…02` post the same query filtering
  `user_hash = caller.user_hash` to `POST /v1/queries/execute`
- **THEN** the first receives only rows with `aaaa…01` and the second only rows with `aaaa…02`

#### Scenario: A caller with no value reads nothing

- **WHEN** a caller with no user hash runs a query whose filter is `user_hash = caller.user_hash`
- **THEN** the response is `200` with no rows, including none of the rows whose `user_hash` is empty

#### Scenario: Negation of an unknown value matches nothing

- **WHEN** a caller with no user hash runs a query filtering `NOT (user_hash = caller.user_hash)` or
  `user_hash != caller.user_hash`
- **THEN** the response is `200` with no rows

#### Scenario: A blank or oversized value is unknown

- **WHEN** a caller's credential yields a whitespace-only user hash, or one longer than 512 bytes, and it runs a
  query filtering `user_hash = caller.user_hash`
- **THEN** the response is `200` with no rows

#### Scenario: The CSV twin resolves the same way

- **WHEN** a caller posts a query filtering `user_hash = caller.user_hash` to `POST /v1/queries/execute-csv`
- **THEN** the CSV body holds only rows with that caller's user hash, and in capped mode exactly the rows
  `POST /v1/queries/execute` returns to that caller for the same query
