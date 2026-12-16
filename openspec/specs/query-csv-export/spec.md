# query-csv-export Specification

## Purpose

The CSV response form of query execution: `POST /v1/queries/execute-csv` and
`POST /v1/queries/execute-sql-csv` return the result `/v1/queries/execute` and
`/v1/queries/execute-sql` would return, as a downloadable RFC 4180 CSV file instead of a JSON
envelope, with the same governance and error contract.
## Requirements
### Requirement: CSV execution endpoints mirror the JSON execution endpoints

The system SHALL expose `POST /v1/queries/execute-csv`, accepting exactly the request body of
`POST /v1/queries/execute` (a structured-query DSL document), and `POST /v1/queries/execute-sql-csv`,
accepting exactly the request body of `POST /v1/queries/execute-sql` (`{"sql": "<statement>"}`,
including statements answered from `INFORMATION_SCHEMA`). Each SHALL execute the request through the
same pipeline as its JSON counterpart, so that everything the counterpart's specs
([structured-query](../structured-query/spec.md), [rest-sql-endpoint](../rest-sql-endpoint/spec.md))
say about the result holds here: the same accepted surface and rejections, the same validation and
function catalog, the same default limit (100) and maximum limit (1000) — a requested limit above the
maximum is rejected, never clamped — the same `INFORMATION_SCHEMA` exemption from those limits, the
same query budget, and the same rows, columns, column names, column order and row order. The CSV
endpoints SHALL NOT be a way to obtain more rows, other rows or other columns than the JSON endpoint
returns for the same request body.

On success the response SHALL be HTTP 200 with `Content-Type: text/csv; charset=UTF-8` and
`Content-Disposition: attachment; filename="result.csv"`, whatever the request's `Accept` header.

Everything above about the default and maximum limits, the query budget and the rule that the CSV endpoints return
no more rows than the JSON endpoint describes **capped mode**, `query.csv.streaming=false`, the default (see "CSV
streaming mode is configured server-wide"), and so does every scenario below that names the maximum limit. In
**streaming mode**, `query.csv.streaming=true`, neither CSV endpoint SHALL apply a default or a maximum limit: the
outermost block SHALL render exactly the page the request stated, and nothing when it stated none — no default page
anywhere in the statement, a late-materialized page block included. A request with no limit (an SQL statement with
no `LIMIT`, a DSL query with no `page`) SHALL return every row it produces, and a stated limit SHALL run as written
whatever its size, a limit above 1000 included. An `OFFSET` with no `LIMIT`, and a DSL offset page with an offset
and no limit, SHALL render as a bare `OFFSET` and return every row after the offset, as on a streamed Flight result
(see the flight-sql-endpoint capability, "Execution reuses structured-query governance"). Inner blocks of a composite statement are unchanged, and every
other rejection the JSON counterpart makes SHALL still be made, with the same columns, column names, column order and
row order. The wall-clock ceiling of a streamed export SHALL be `query.csv.stream-timeout` rather than the query
budget's, and a statement exceeding it before the first row SHALL be refused with HTTP 422 `query_budget_exceeded`
naming `query.csv.stream-timeout` alone. The query budget's memory ceiling and spill threshold SHALL apply per
statement; a streamed export refused for the memory ceiling SHALL name `query.budget.*` alone, not
`query.csv.stream-timeout`, and a sort SHALL spill to disk at the spill threshold rather than being refused at the memory ceiling, as on a
streamed Flight result. In streaming mode the same request body can return more rows on a CSV endpoint than on its
JSON counterpart, and the system SHALL promise nothing about which rows the two share unless the query has a total
`ORDER BY`. Heavy columns are read as the translation renders them: a request with no limit is not
late-materialized (see the structured-query capability, "Projection-only enrichment columns are fetched for the
returned page only"), so it reads the enrichment over its window, and one whose read exceeds the memory ceiling SHALL
fail with the budget error. A statement answered from `INFORMATION_SCHEMA` SHALL be answered exactly as in capped
mode. Streaming mode SHALL NOT change `POST /v1/queries/execute` or `POST /v1/queries/execute-sql`.

#### Scenario: DSL query returns its result as CSV

- **WHEN** a client posts a valid row-mode DSL query projecting two columns to `/v1/queries/execute-csv`
- **THEN** the response is HTTP 200 with content type `text/csv; charset=UTF-8`, an attachment
  disposition named `result.csv`, and a body of one header row followed by one record per result
  row, in the order `/v1/queries/execute` returns them

#### Scenario: SQL statement returns its result as CSV

- **WHEN** a client posts `{"sql": "SELECT request_id FROM dial_usage_log LIMIT 10"}` to
  `/v1/queries/execute-sql-csv`
- **THEN** the response is HTTP 200 CSV whose header is `request_id` and whose records are the rows
  `/v1/queries/execute-sql` returns for the same body

#### Scenario: Catalog statement returns CSV without the page limit

- **WHEN** a client posts an unbounded `SELECT` against `INFORMATION_SCHEMA.COLUMNS` whose result
  exceeds the default page limit to `/v1/queries/execute-sql-csv`
- **THEN** every catalog row is returned as a CSV record, exactly as `/v1/queries/execute-sql` would
  return them

#### Scenario: Limit above the maximum is rejected, not exported

- **WHEN** a client posts a query whose limit exceeds the maximum limit to either CSV endpoint in capped mode
- **THEN** the response is the same HTTP 400 `bad_request` `ErrorView` the JSON counterpart returns,
  and no CSV is produced

#### Scenario: Accept header does not change the success response

- **WHEN** a client posts a valid query to a CSV endpoint with `Accept: application/json`
- **THEN** the response is still HTTP 200 `text/csv`

#### Scenario: Streaming mode returns every row of a request with no limit

- **WHEN** `query.csv.streaming` is `true` and a client posts to `/v1/queries/execute-sql-csv` a statement with no
  `LIMIT`, or to `/v1/queries/execute-csv` a row-mode query with no `page`, over more rows than one group of the
  export holds and more than the maximum limit
- **THEN** the response is HTTP 200 CSV whose header row is followed by one record for every row the statement
  produces, in statement order, and the response carries no `Content-Length`

#### Scenario: Streaming mode runs a limit above the maximum as written

- **WHEN** `query.csv.streaming` is `true` and a client posts `LIMIT 1500` to `/v1/queries/execute-sql-csv`, or an
  offset page with `limit` 1500 to `/v1/queries/execute-csv`, over more than 1500 rows
- **THEN** the response is HTTP 200 CSV with exactly 1500 records, and the same body posted to the JSON counterpart
  is still refused with HTTP 400 `bad_request`

#### Scenario: Streaming mode streams a composite and a set-operation statement

- **WHEN** `query.csv.streaming` is `true` and a client posts to `/v1/queries/execute-sql-csv` a join, and a
  `UNION ALL`, each with no outer `LIMIT` and producing more rows than the default limit
- **THEN** each response holds a record for every row the statement produces

#### Scenario: Streaming mode leaves catalog statements and the JSON endpoints unchanged

- **WHEN** `query.csv.streaming` is `true`, and a client posts an unbounded `SELECT` against
  `INFORMATION_SCHEMA.COLUMNS` to `/v1/queries/execute-sql-csv` and a statement with no `LIMIT` to
  `/v1/queries/execute-sql`
- **THEN** the CSV holds every catalog row, as in capped mode, and the JSON response holds at most 100 rows

#### Scenario: Streaming mode runs an offset with no limit as a bare offset

- **WHEN** `query.csv.streaming` is `true` and a client posts to `/v1/queries/execute-sql-csv` a statement ordered by
  a column with `OFFSET 2990` and no `LIMIT`, or to `/v1/queries/execute-csv` an offset page with `offset` 2990 and no
  `limit`, over 3000 rows
- **THEN** the response is HTTP 200 CSV holding the last 10 rows in order

#### Scenario: A streamed export past its ceiling before the first row is refused

- **WHEN** `query.csv.streaming` is `true` and a statement runs longer than `query.csv.stream-timeout` before it
  produces its first row
- **THEN** the response is HTTP 422 `query_budget_exceeded` in the `ErrorView` shape, naming
  `query.csv.stream-timeout`, and no CSV is produced

#### Scenario: A streamed heavy export over too large a window is refused

- **WHEN** `query.csv.streaming` is `true` and a request with no limit projects a heavy payload column over a window
  whose payload read exceeds the memory ceiling before the first row
- **THEN** the response is HTTP 422 `query_budget_exceeded` in the `ErrorView` shape, naming the memory ceiling and
  `query.budget.*`, not `query.csv.stream-timeout`, and no CSV is produced

### Requirement: CSV dialect and header row

The body SHALL be CSV per RFC 4180, encoded as UTF-8 without a byte-order mark: fields separated by
`,`, every record (the header included) terminated by `CRLF`. A field SHALL be enclosed in double
quotes when it contains `,`, `"`, `CR` or `LF`, or when it is the empty string, and a `"` inside a
quoted field SHALL be doubled; otherwise it SHALL be written unquoted. The first record SHALL always
be a header naming the result's columns in result order, using the same names the JSON counterpart
uses as row keys — present **even when the result has no rows**, in which case the body is exactly
the header record.

#### Scenario: Empty result yields a header-only file

- **WHEN** a valid query projecting `request_id` and `model` matches no rows
- **THEN** the body is exactly `request_id,model` followed by `CRLF`

#### Scenario: Special characters are quoted

- **WHEN** a string cell holds `say "hi", then` followed by a line break and `bye`
- **THEN** the field is written as `"say ""hi"", then` + line break + `bye"`, and the record count
  of the parsed file equals the result's row count plus one

#### Scenario: Unnamed SQL expression keeps its derived header name

- **WHEN** a client posts `{"sql": "SELECT count(*) FROM dial_usage_log"}` to `/v1/queries/execute-sql-csv`
- **THEN** the header record is `count`, never `EXPR$0`

### Requirement: CSV cells render the JSON value unchanged

Each cell SHALL carry the value the JSON counterpart's row carries for that column, rendered as text
and never otherwise rewritten:

- a JSON `null` SHALL be an empty, unquoted field; an empty string SHALL be the quoted field `""`,
  so the two stay distinguishable;
- a string SHALL be its characters as-is;
- a number or boolean SHALL be its JSON literal text (`42`, `3.5`, `true`);
- an `array`, `object` or `map` cell SHALL be its compact JSON text exactly as the JSON body would
  serialize it (e.g. `["a",null]`, `{"http.method":"GET"}`), then quoted per the dialect rules.

The system SHALL NOT alter a value to defend spreadsheet applications — a string beginning with `=`,
`+`, `-` or `@` SHALL be written as-is.

#### Scenario: Null and empty string are distinguishable

- **WHEN** one row has a null enrichment column and another has the empty string in a string column
- **THEN** the null renders as an empty unquoted field and the empty string renders as `""`

#### Scenario: Structured cells render as compact JSON

- **WHEN** a query projects an `array` cell `["a", null]` and a `map` cell `{"http.method": "GET"}`
- **THEN** the fields are `"[""a"",null]"` and `"{""http.method"":""GET""}"`

#### Scenario: Formula-like strings are not escaped

- **WHEN** a string cell holds `=SUM(A1:A2)`
- **THEN** the field is written as `=SUM(A1:A2)`

### Requirement: Total count travels in a response header

`POST /v1/queries/execute-csv` SHALL return `totalCount` in an `X-Total-Count` response header, and
SHALL NOT add it to the body, when the JSON counterpart would populate it (a DSL row-mode query whose
offset page sets `include_total`). When `totalCount` would be null — always on
`execute-sql-csv` — the header SHALL be absent.

In streaming mode (`query.csv.streaming=true`) `include_total` SHALL be ignored: no count SHALL be taken, the header
SHALL be absent, and the request SHALL NOT be refused for setting it, so a body that runs on
`POST /v1/queries/execute` runs on the CSV endpoint unchanged.

#### Scenario: include_total yields X-Total-Count

- **WHEN** a row-mode query with an offset page setting `include_total: true` is posted to
  `/v1/queries/execute-csv` in capped mode
- **THEN** the response carries `X-Total-Count` equal to the count of all rows matching the filter,
  and the body holds only the header and the page's rows

#### Scenario: No total, no header

- **WHEN** a query that does not request the total is posted to either CSV endpoint
- **THEN** the response has no `X-Total-Count` header

#### Scenario: Streaming mode ignores include_total

- **WHEN** `query.csv.streaming` is `true` and a row-mode query with an offset page setting `include_total: true` is
  posted to `/v1/queries/execute-csv`
- **THEN** the response is HTTP 200 CSV holding the page's rows, it has no `X-Total-Count` header, and no count
  statement is run

### Requirement: CSV endpoint errors keep the ErrorView contract

A failure on either CSV endpoint SHALL return the same HTTP status and `ErrorView` JSON body
(`Content-Type: application/json`) as the JSON counterpart returns for the same request — 400
`bad_request` for malformed bodies and validation or translation failures, 422
`query_budget_exceeded` for an exhausted query budget, 503 `clickhouse_unavailable` for an
unreachable ClickHouse, and 401 `unauthorized` / 403 `forbidden` from the security layer — and SHALL
do so **even when the request's `Accept` header admits only `text/csv`**. A failure SHALL never
produce a partial CSV body or an empty response in place of the `ErrorView`.

In streaming mode (`query.csv.streaming=true`) this SHALL hold for every failure before the first byte of the body is
sent. Nothing SHALL be written until the first group of rows is ready or the statement has ended, so a validation
error, a budget refusal, an unreachable ClickHouse and a refused export slot (HTTP 429, see "A streamed CSV export is
paced by its client and ends with it") all arrive as the `ErrorView` with their status, and the re-run on the primary
replica (see the clickhouse-replication capability) can still happen. A failure after the first byte SHALL end the
transfer incomplete, as that requirement states, and SHALL NOT append an `ErrorView` or any other text to the records
already sent.

#### Scenario: Validation failure under Accept text/csv

- **WHEN** a client posts a DSL query naming an unknown field to `/v1/queries/execute-csv` with
  `Accept: text/csv`
- **THEN** the response is HTTP 400 with content type `application/json` and an `ErrorView` body
  whose `error` is `bad_request`

#### Scenario: SQL translation failure

- **WHEN** a client posts `{"sql": "SELECT no_such_column FROM dial_usage_log"}` to
  `/v1/queries/execute-sql-csv`
- **THEN** the response is HTTP 400 `bad_request` in the `ErrorView` shape, naming the unknown column

#### Scenario: A streamed export that fails before its first row is an ErrorView

- **WHEN** `query.csv.streaming` is `true`, a slot is free, and a client posts to either CSV endpoint a query naming
  an unknown field, or a statement that ClickHouse fails before producing a row
- **THEN** the response is the `ErrorView` the JSON counterpart returns for that failure, with its status and content
  type `application/json`, and no CSV byte is sent

### Requirement: CSV endpoints inherit query access control

The CSV endpoints SHALL be authorized exactly as the JSON execution endpoints (see `authentication`):
in `oidc` mode the caller SHALL hold `TABLE_READ` on every table the query resolves, globally or granted
on that table, and a table it may not read SHALL be reported as an unknown entity. A column the caller's
effective read-column policy on the owning table excludes — a sensitive column under the `non_sensitive`
selector among them — SHALL be invisible to that caller — absent from a wildcard projection's header and
records, and rejected as an unknown field when referenced. A sensitive column the policy admits (the `all`
selector, or an explicit list naming it) SHALL export with no further clearance. No endpoint-specific
access rule SHALL be added.

#### Scenario: Unauthenticated caller rejected in oidc mode

- **WHEN** `security.mode=oidc` and a client posts to `/v1/queries/execute-csv` without credentials
- **THEN** the response is HTTP 401 `unauthorized` in the `ErrorView` shape

#### Scenario: Sensitive column is an unknown field for a read-only caller

- **WHEN** a `READ_ONLY_ADMIN` caller posts a query referencing a sensitive column to either CSV
  endpoint
- **THEN** the response is HTTP 400 `bad_request` in the `ErrorView` shape, exactly as the JSON
  counterpart rejects it, and no CSV is produced

#### Scenario: A read-only caller executes to CSV

- **WHEN** a `READ_ONLY_ADMIN` caller posts a valid query over non-sensitive columns to either CSV
  endpoint
- **THEN** the response is HTTP 200 CSV

#### Scenario: An explicitly listed sensitive column exports

- **GIVEN** a caller whose only reading role carries, on the queried table, an explicit column list naming a
  sensitive column
- **WHEN** it posts a query selecting that column to either CSV endpoint
- **THEN** the response is HTTP 200 CSV whose header and records carry the column

### Requirement: CSV cells of a computed field carry its completed value

`POST /v1/queries/execute-csv` and `POST /v1/queries/execute-sql-csv` SHALL accept a projection of the computed
fields `dial_usage_log_payload.request_body_full` and `dial_usage_log_payload.request_body_rebuild` exactly where
their JSON counterparts accept it, and SHALL refuse every other use with the same HTTP 400 `bad_request` `ErrorView`
(see the structured-query capability, "Computed fields are projection-only and completed after the statement
runs"). Each cell SHALL carry the completed value the JSON counterpart's row carries — the rebuilt body's JSON text,
quoted per the dialect rules, and the status as its string value — never the stored body in its place and never an
internal helper column. In capped mode the rebuild SHALL run under the bounds of the data-sync capability ("A rebuilt
request body is readable beside the stored one") for the whole export: rows whose chains exceed them SHALL be exported
as their stored body with the status `partial`, and the export SHALL NOT fail for that reason.

In streaming mode each **group** of rows read from ClickHouse (up to 1024 rows, ending earlier once its rows are
estimated at `query.stream.group-max-bytes`, 8 MiB by default; with a rebuilt body projected, each row counted as no
less than the average completed row last measured, and a group up to `query.stream.rebuilt-group-start-rows` rows, 16
by default, until then; see "A streamed CSV export is paced by its client and ends with it")
SHALL be one read for those bounds: every group SHALL
be completed before any of its records is written, the bounds SHALL apply to each group afresh, and the group's
rebuild statements SHALL run once its rows have been read, while the row statement stays open, under what is left of
`query.csv.stream-timeout`. A group whose chains exceed the bounds SHALL export the rows it could not complete as
their stored body with the status `partial`, and SHALL NOT fail the export for that reason.

#### Scenario: A CSV export of rebuilt bodies

- **WHEN** a client posts to `/v1/queries/execute-csv` a row-mode query selecting `trace_id` and
  `dial_usage_log_payload.request_body_full` for rows stored in delta form
- **THEN** the header is `trace_id,dial_usage_log_payload.request_body_full`, and each record's second field is the
  JSON text `/v1/queries/execute` returns for that row

#### Scenario: A misuse is refused before any CSV is produced

- **WHEN** a client posts to `/v1/queries/execute-sql-csv` a statement ordering by
  `"dial_usage_log_payload.request_body_full"`
- **THEN** the response is HTTP 400 `bad_request` `ErrorView`, and no CSV is produced

#### Scenario: A streamed export completes each group of rebuilt bodies

- **WHEN** `query.csv.streaming` is `true` and a client exports `dial_usage_log_payload.request_body_full` over delta
  rows spanning several groups, each of whose chains fit within the bounds
- **THEN** every record carries the rebuilt body, and the status of every row is `rebuilt`

### Requirement: CSV streaming mode is configured server-wide

The CSV endpoints' mode SHALL be selected by `query.csv.streaming` (default `false`): `false` selects **capped
mode**, and `true` selects **streaming mode** for every CSV request and every client alike, with no per-request opt-in
or opt-out. A streamed export's wall-clock ceiling SHALL be configurable via `query.csv.stream-timeout` (default `1h`),
and the number of streamed exports running at once via `query.csv.max-concurrent-streams` (default `4`). A
`query.csv.stream-timeout` under one second or above 36500 days (the bounds `flight.stream-timeout` has), or a `query.csv.max-concurrent-streams` under `1`, SHALL fail startup with a message
naming the property, whether or not streaming is on. The two latter properties SHALL have no effect
while streaming is off. All `query.csv.*` properties SHALL be env-driven (`QUERY_CSV_STREAMING`,
`QUERY_CSV_STREAM_TIMEOUT`, `QUERY_CSV_MAX_CONCURRENT_STREAMS`) with descriptions documented only in
`docs/configuration.md`.

Each streamed export holds one ClickHouse connection for its whole length, and a second one briefly per group when it
projects a computed field. The service's ClickHouse connection pool SHALL therefore grow by two connections for each
streamed export and each Flight stream the configuration admits at once, in either Flight mode, since a capped Flight
read holds a connection too, counting each limit only when its surface is enabled, so that with every admitted stream running the other reads still have the connections they have with neither surface enabled. The pool is shared by every read and reserves nothing.

#### Scenario: Capped mode is the default

- **WHEN** the service starts with no `query.csv.*` property set
- **THEN** both CSV endpoints keep the default limit of 100, the maximum of 1000 and the query budget's wall-clock
  ceiling

#### Scenario: An invalid stream timeout fails startup

- **WHEN** the service starts with `query.csv.stream-timeout=500ms`
- **THEN** startup fails with a message naming `query.csv.stream-timeout`

#### Scenario: A stream timeout too large to compute with fails startup

- **WHEN** the service starts with `query.csv.stream-timeout=36501d`
- **THEN** startup fails with a message naming `query.csv.stream-timeout`

#### Scenario: An invalid concurrency limit fails startup

- **WHEN** the service starts with `query.csv.max-concurrent-streams=0`
- **THEN** startup fails with a message naming `query.csv.max-concurrent-streams`

### Requirement: A streamed CSV export is paced by its client and ends with it

In streaming mode a CSV export SHALL read rows from ClickHouse as ClickHouse produces them — the statement SHALL NOT
ask ClickHouse to hold its result until the query ends — and write each group of rows as CSV records once the group
is complete, without ever holding the whole result in memory, on ADAS or on ClickHouse. Its statement SHALL carry the
query id of a streamed statement, `adas-query-stream-{uuid}`, so it can be found in `system.query_log` and stopped.
The CSV dialect, the header row and the rendering of every cell SHALL be those of capped mode.

**Concurrency.** At most `query.csv.max-concurrent-streams` streamed exports SHALL run at once, counted apart from the
Flight transport's streams. A request past the limit SHALL be refused at once, before any statement is sent, with
HTTP 429 and an `ErrorView` whose `error` is `csv_stream_limit_reached`. The slot SHALL be held from before the statement is sent
until the response has ended, and SHALL be released on every outcome. A statement answered from
`INFORMATION_SCHEMA` SHALL take no slot. Before a slot is taken, on both endpoints, the request body SHALL be read and
its bean validation run, and on `execute-sql-csv` the statement SHALL also be parsed and planned; a request any of
these refuses SHALL get its HTTP 400 whether or not a slot is free. The checks of the query builder pass — an unknown
entity, field or function, a hidden column, a misused computed field and the like, as far as planning has not already
found them — SHALL run once the slot is held, so while every slot is taken a request failing only those SHALL be
refused with 429 rather than with the 400 it would otherwise get. Authentication and authorization by the security
layer precede the slot.

**Response.** Rows SHALL be read in groups. A group SHALL end at 1024 rows, the row bound of a streamed Flight
result's group by default, or once its rows are estimated at `query.stream.group-max-bytes` (8 MiB by default),
whichever comes first; a row that would take a group's estimate past that size SHALL start the next group. Rows SHALL
never be split or reordered. The estimate is taken from the values as read (a string by its length in characters, a
byte array by its length, an array, tuple or map by its elements, any other value a small fixed size), not from the
bytes sent, and a group can be larger than it: a single row estimated above that size SHALL be a group of its own, and
text outside ASCII, or CSV quoting, takes more bytes than it has characters. A rebuilt body (`request_body_full`) does
not exist when its row is read, so for a statement projecting one each row SHALL count as the larger of its own size
as read and the average completed row last measured, and until that average has been measured a group SHALL hold up
to `query.stream.rebuilt-group-start-rows` rows (16 by default) whatever they rebuild to. Both properties are shared
with Flight SQL streaming (see the flight-sql-endpoint capability, "A streamed result is paced by its client and ends
with it"). The average is the latest completed group's, over its rows that have a body; a group with none measures nothing (see
the data-sync capability, "A rebuilt request body is readable beside the stored one"). A later group is therefore
larger than the estimate when its rows rebuild to more than that average. A statement projecting no rebuilt body,
`request_body_rebuild` alone included, SHALL do neither. Nothing SHALL be written until the first group of rows is ready or the statement has ended. Then the response SHALL be HTTP
200 with the content type and disposition of capped mode and no `Content-Length`, the header record, and each group's
records as the group arrives. A result with no rows SHALL be the header record alone, on
both endpoints.

**Pacing.** While the client is slow to read, the write SHALL block and the server SHALL NOT read further rows from
ClickHouse, so a slow client slows the query rather than growing server memory. A client that stops reading without
disconnecting SHALL lose its export once the server's blocked write times out (the embedded server's connection
timeout, 60 seconds unless `server.tomcat.connection-timeout` sets it): the transfer SHALL end incomplete, the
export's statements SHALL be stopped and the slot SHALL be released. ClickHouse drops a statement whose reader has
stalled for its `http_send_timeout` (30 seconds by default) sooner, but the blocked write learns of it only when it
ends, so the slot is held until the write timeout and the export can then only end incomplete. A rebuild of a group
that outlasts ClickHouse's send timeout SHALL end the export the same way. A client that keeps reading has to take each
group within that timeout, because the server reads nothing more of the row statement while it rebuilds a group
or writes it, so the rebuild of a group and the client's taking of it share the one send-timeout window; groups are kept
to about `query.stream.group-max-bytes` where their size can be estimated (see **Response**), and a client too slow
for a group can lose its export the same way.

**Disconnect.** A client that disconnects partway through the download SHALL stop its export at the next write: the
server SHALL send nothing further, stop every ClickHouse statement of the export by its query id on the replica
running it, release the slot, and report nothing. Stopping a row statement that has sent rows and is computing its
next block requires the read user to hold `SELECT ON system.processes`; without the grant the kill SHALL be logged as
refused and such a statement runs on in ClickHouse until it next sends rows or reaches `query.csv.stream-timeout`,
while a statement that is sending rows SHALL still stop, because the server drops its connection. Rebuild statements
run before the write, so none is in flight when a write fails. The documentation SHALL therefore name the
grant as needed wherever CSV streaming is on, as it does wherever Flight is enabled. A client that disconnects before the first
row SHALL NOT be noticed: its statement SHALL run until it produces a row, at which point the write fails and the
export stops, or until `query.csv.stream-timeout`, and it SHALL hold its slot meanwhile, whatever the read user's
grants.

**Failure after the first byte.** An export that fails after its first byte is sent — a ClickHouse error, the time
ceiling, an unreachable replica, a failure in the service — SHALL end the connection without completing the
response, so the client's read of the body fails, and SHALL NOT write anything after the records already sent: no
`ErrorView` and no error text. A client SHALL treat a transfer that did not complete as an incomplete export. The
failure SHALL be logged with the number of rows already sent, its message in the SQL log only; a JVM `Error` SHALL be
logged whole and SHALL end the export the same way. Because the access log and the request metrics record such a
response as a 200, every export that ends incomplete after its first byte SHALL be counted once on the counter
`query.csv.stream.incomplete`, tagged `reason`: `client` when its client disconnected or stopped reading, `failure`
for any other cause. An export that completes, or fails before its first byte, SHALL NOT be counted. A failure ClickHouse
reports partway through its response SHALL end the export this way, never be read as the end of the result, and no
byte of the error ClickHouse writes into its body SHALL reach the client as a record. A ClickHouse response that names
no tag for such an error (no `X-ClickHouse-Exception-Tag` header) SHALL be refused before any row is sent, with HTTP
503 `clickhouse_unavailable`, because its error could not be told from rows. An export that ends early for any reason
SHALL drop its connection to ClickHouse rather than read the rest of the result. The re-run on the primary replica
SHALL happen only while no record has been written.

#### Scenario: A result many groups long arrives complete and in order

- **WHEN** `query.csv.streaming` is `true` and a client downloads an export of many groups of rows, reading it slowly
- **THEN** the body is the header record followed by every row in statement order, the response ends complete, and the
  server holds no more than one group of rows at a time

#### Scenario: A group of heavy rows ends at the byte cap

- **WHEN** `query.csv.streaming` is `true`, `query.stream.group-max-bytes` is at its default of 8 MiB, and an export's
  rows are each estimated at about 1 MiB, with one row among them estimated above 8 MiB
- **THEN** each group the server reads before writing holds about eight rows rather than 1024, the row above 8 MiB is
  a group of its own, and the body holds every row complete and in statement order

#### Scenario: An export that ends incomplete is counted

- **WHEN** `query.csv.streaming` is `true`, one export fails in ClickHouse after its first records were sent, and
  another export's client disconnects partway through
- **THEN** `query.csv.stream.incomplete` counts one export with `reason` `failure` and one with `reason` `client`, and
  an export that completes or fails before its first byte adds nothing to it

#### Scenario: An empty streamed result is the header alone

- **WHEN** `query.csv.streaming` is `true` and a DSL query projecting `trace_id` and `deployment`, or the statement
  `SELECT trace_id, deployment FROM dial_usage_log` posted to `/v1/queries/execute-sql-csv`, matches no rows
- **THEN** the body is exactly `trace_id,deployment` followed by `CRLF`

#### Scenario: A saturated export limit is refused with 429

- **WHEN** `query.csv.streaming` is `true`, `query.csv.max-concurrent-streams` exports are running, and another
  client posts a valid query to either CSV endpoint
- **THEN** the response is HTTP 429 in the `ErrorView` shape with `error` `csv_stream_limit_reached`, no statement is
  sent to ClickHouse, and a request posted once a running export has ended succeeds

#### Scenario: Saturation can precede a validation error

- **WHEN** every export slot is taken and a client posts to `/v1/queries/execute-csv` a query naming an unknown field
- **THEN** the response is HTTP 429 `csv_stream_limit_reached`, not HTTP 400

#### Scenario: Saturation does not hide a body or a statement refused before the slot

- **WHEN** every export slot is taken and a client posts to `/v1/queries/execute-csv` a body that fails bean
  validation (no `mode`), or to `/v1/queries/execute-sql-csv` a statement that fails planning (an unknown column)
- **THEN** the response is HTTP 400 `bad_request` in the `ErrorView` shape, not HTTP 429

#### Scenario: A catalog statement takes no slot

- **WHEN** every export slot is taken and a client posts a `SELECT` against `INFORMATION_SCHEMA.COLUMNS` to
  `/v1/queries/execute-sql-csv`
- **THEN** the response is HTTP 200 CSV holding every catalog row

#### Scenario: A failure after the first row leaves the transfer incomplete

- **WHEN** `query.csv.streaming` is `true` and an export fails after its first records were sent, through its time
  ceiling or a ClickHouse error
- **THEN** the client's read of the response body fails rather than ending cleanly, the bytes it received contain no
  `ErrorView` text, every record it received is a row the statement produced, and the slot is released

#### Scenario: A client that disconnects stops the statement

- **WHEN** `query.csv.streaming` is `true` and a client closes its connection after reading the first records of a
  large export
- **THEN** the export's statement is no longer running in ClickHouse within seconds, and the slot is released

#### Scenario: A client that stops reading loses its export

- **WHEN** `query.csv.streaming` is `true` and a client reads the first records of an export larger than the
  transport's buffers, then reads nothing and keeps the connection open
- **THEN** the transfer ends incomplete once the server's write timeout passes (60 seconds by default), the export's
  statement is no longer running in ClickHouse, and the slot is released

#### Scenario: A response without the exception tag is refused

- **WHEN** `query.csv.streaming` is `true` and ClickHouse's response to the export's statement carries no
  `X-ClickHouse-Exception-Tag` header
- **THEN** the response is HTTP 503 `clickhouse_unavailable` in the `ErrorView` shape, and no CSV is produced

#### Scenario: Capped mode is unchanged

- **WHEN** `query.csv.streaming` is `false`
- **THEN** both CSV endpoints return what they returned before streaming mode existed, with a `Content-Length`, the
  `X-Total-Count` header where requested, and the query budget's wall-clock ceiling

