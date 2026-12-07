## MODIFIED Requirements

### Requirement: Execution reuses structured-query governance

Every Flight query SHALL execute through the same execution path as `POST /v1/queries/execute`: a
single-block statement by constructing a `StructuredQuery`, a composite statement (one that joins, reads a
derived table or CTE, carries a subquery, or combines branches with a set operation — see the
sql-query-translation contract) by executing the
composite plan the shared front end produces. All structured-query governance SHALL apply unchanged with
two exceptions, the row ceiling and the wall-clock ceiling: entity and field validation in every block, the
closed function catalog, sensitive-column masking, `final` deduplication, the query budget's memory ceilings
and enrichment join rules apply as-is, while the maximum number of rows a Flight query may return is the
Flight transport's own — none in streaming mode, and in capped mode, the default, the configured cap
`flight.max-rows` — rather than the shared 1000-row maximum, and the wall-clock ceiling of every Flight statement — in capped and streaming mode alike, and for
the rebuild statements it triggers, each under what is left — is the Flight transport's own
`flight.stream-timeout` rather than the query budget's. The REST and DSL surfaces, and the CSV surfaces in their
capped mode, keep the query budget's wall-clock ceiling; a streamed CSV export runs under its own
`query.csv.stream-timeout` (see the query-csv-export capability). A Flight statement exceeding `flight.stream-timeout` SHALL fail with
`INVALID_ARGUMENT` and a message naming the ceiling and its configured value. A refusal SHALL name the property that
sets the ceiling it exceeded: `flight.stream-timeout` alone for the wall-clock ceiling, `query.budget.*` alone for the
memory ceiling. That the Flight ceiling exceeds
the REST ceiling is deliberate: Flight streams Arrow record batches with per-request Arrow memory bounded
by `flight.request-memory-limit-bytes` and concurrency bounded by `flight.max-concurrent-streams`, whereas
the REST surfaces materialize a JSON document. For a composite statement the ceiling, the clamp and the
truncation probe below apply to the **outermost** block; an inner block's `LIMIT`/`OFFSET` is executed as
written and an inner block without one is not bounded. For a set-operation statement the outermost block
is the combined result, so the cap, the clamp and the probe count the rows the branches produce together.

`flight.max-rows` is a **ceiling on the number of rows the endpoint returns**, not a constraint on the
`LIMIT` literal a client may write. No statement SHALL be rejected for the size of its `LIMIT`
(**BREAKING**: superseding the rule that a `LIMIT` above `flight.max-rows` is rejected with
`INVALID_ARGUMENT` naming the requested limit and the cap). A `LIMIT` far above the cap is how BI tools
express a self-protection bound — Power BI's DirectQuery generator emits `LIMIT 1000001` on results of
a few dozen rows — and refusing it blocks queries the endpoint can answer while protecting nothing.

The governing distinction is therefore whether the client stated a bound **that ADAS can honour**:

- A statement with an explicit `LIMIT n` where `n <= flight.max-rows` SHALL return up to `n` rows with
  no truncation error and no probe: the caller asked for a bound, so stopping at it is not a surprise.
- Every other statement — one whose `LIMIT` was not stated (no `LIMIT` at all, or an `OFFSET` with no
  `LIMIT`), **or one whose explicit `LIMIT` exceeds `flight.max-rows`** — SHALL be executed under an
  implicit bound of `flight.max-rows`, with its effective limit clamped to the cap. Such a statement
  SHALL NOT be rejected for lacking a `LIMIT` or for stating an oversized one (**BREAKING**:
  superseding `flight-sql-catalog-metadata`, which rejected every statement without an explicit
  `LIMIT`; that rule blocked results that cannot truncate, such as `SELECT count(*)`, and every query a
  BI tool's DirectQuery generator emits).

Whether the limit was stated SHALL be carried explicitly by the translation and SHALL NOT be inferred
from the limit's value; whether a stated limit can be honoured SHALL be decided by comparing it to the
configured cap, so a non-default `flight.max-rows` governs both the clamp and the ceiling.

A statement executed under the implicit bound SHALL be executed requesting one row more than the cap,
and:

- if more than `flight.max-rows` rows are returned, the call SHALL fail with `INVALID_ARGUMENT` naming
  the configured cap and both remedies (add an explicit `LIMIT`, or aggregate), and SHALL NOT stream a
  partial page;
- otherwise the rows SHALL be streamed, and the extra probe row SHALL NEVER be visible to the client.

Any `OFFSET` the statement carried SHALL be preserved when the limit is clamped.

Because `getFlightInfo` validates without executing, a truncation failure can only surface at `doGet`:
`getFlightInfo` SHALL succeed for such a statement and the stream SHALL then fail. Consequently a
query's success depends on the data as well as the statement — a result that fits the cap today may
exceed it later — and a client that supplies an explicit `LIMIT` within the cap is not subject to it.
The clamp SHALL be applied on the `doGet` ticket path as well as at `getFlightInfo`, because the ticket
carries client-supplied SQL and a hand-forged ticket must not reach execution unbounded.

The REST surfaces are unaffected: `POST /v1/queries/execute-sql`, `POST /v1/queries/execute`, and the
translation endpoints SHALL keep the shared default limit of 100 and maximum of 1000, including their
existing silent truncation of an unbounded query to the default and their rejection of an explicit
`limit` above the shared maximum. The clamp specified here SHALL NOT be extended to them: it is a
property of a streaming transport whose clients write guard rails, not of a caller hand-writing a page
size.

Everything above about the cap, the clamp, the probe row and the rule that a partial page is never streamed
describes **capped mode**, a `flight.max-rows` of at least `1`, and so does every scenario below that names the cap
or the clamp; an "unbounded" statement in them is one that states no `LIMIT`. In **streaming mode**, `flight.max-rows` of `-1`, there is no cap: the outermost
block SHALL render exactly the `LIMIT`/`OFFSET` the statement stated, and nothing when it stated none — no
default page anywhere in the statement, a late-materialized page block included — so a statement with no
`LIMIT` SHALL return every row it produces, an explicit `LIMIT` SHALL be executed as written whatever its size,
no probe row SHALL be requested, and no statement SHALL fail for the size of its result. Inner blocks of a
composite statement are unchanged. The
rows SHALL be streamed as ClickHouse produces them (see "A streamed result is paced by its client and ends
with it"). Streaming mode applies to every Flight client alike, so a statement with no `LIMIT` over a large
entity streams the whole result rather than failing fast. Heavy columns are read as the translation renders
them: a statement that is not late-materialized — one with no `LIMIT` among them (see the structured-query
capability, "Projection-only enrichment columns are fetched for the returned page only") — reads the
enrichment over its window, and one whose read exceeds the memory ceiling SHALL fail with the budget error.
Streaming mode SHALL NOT change the REST, DSL or CSV surfaces. The CSV surfaces have a streaming mode of their own,
selected by `query.csv.streaming` independently of `flight.max-rows`, which reuses the streaming read described here
(see the query-csv-export capability, "A streamed CSV export is paced by its client and ends with it").

#### Scenario: Limit above the configured cap is clamped, not rejected

- **WHEN** a client runs the Power BI DirectQuery statement
  `select "deployment", "C1" from (select "deployment", SUM("total_price") as "C1" from "adas"."dial_usage_log" group by "deployment") as "ITBL" where not "C1" is null LIMIT 1000001 OFFSET 0`
  via Flight in capped mode with `flight.max-rows=10000`, and the aggregate produces fewer rows than the cap
- **THEN** the call succeeds and every result row is streamed — the `LIMIT` literal alone causes no
  error

#### Scenario: Clamped limit still fails on an oversized result

- **WHEN** a client runs a statement whose explicit `LIMIT` exceeds `flight.max-rows` and whose result
  exceeds `flight.max-rows`
- **THEN** `getFlightInfo` succeeds, the `doGet` stream fails with `INVALID_ARGUMENT` naming the cap and
  the remedies, and no rows are delivered to the client

#### Scenario: Unbounded query under the cap succeeds

- **WHEN** a client runs `SELECT project_id FROM dial_usage_log` with no `LIMIT` and the entity holds
  fewer rows than `flight.max-rows`
- **THEN** every matching row is streamed and no error is raised

#### Scenario: Unbounded query over the cap fails without a partial page

- **WHEN** a client runs `SELECT project_id FROM dial_usage_log` with no `LIMIT` and the entity holds
  more than `flight.max-rows` rows
- **THEN** `getFlightInfo` succeeds, the `doGet` stream fails with `INVALID_ARGUMENT` naming the cap and
  the remedies, and no rows are delivered to the client

#### Scenario: Unbounded aggregate succeeds

- **WHEN** a client runs `SELECT count(*) AS n FROM dial_usage_log` with no `LIMIT` over an entity of any
  size
- **THEN** the single aggregate row is returned and no error is raised, because one row cannot exceed the
  cap

#### Scenario: Probe row never reaches the client

- **WHEN** a query executed under the implicit bound — whether it stated no `LIMIT` or one above the cap
  — returns exactly `flight.max-rows` rows
- **THEN** exactly `flight.max-rows` rows are streamed; the extra row requested to detect truncation is
  never part of the result

#### Scenario: Explicit limit stops at the bound

- **WHEN** a client runs `SELECT project_id FROM dial_usage_log LIMIT 7` where far more rows match
- **THEN** exactly 7 rows are streamed and no truncation error is raised

#### Scenario: Offset survives the clamp

- **WHEN** a client runs a statement with an explicit `LIMIT` above the cap and a non-zero `OFFSET`
- **THEN** the offset is applied and the result is bounded by the cap, exactly as it would be for the
  same statement with no `LIMIT`

#### Scenario: Offset without limit is bounded, not rejected

- **WHEN** a client runs `SELECT project_id FROM dial_usage_log ORDER BY total_tokens OFFSET 5` with no
  `LIMIT`
- **THEN** the query executes under the implicit cap instead of being rejected

#### Scenario: Configured cap governs the clamp

- **WHEN** `flight.max-rows` is configured to 5 and a client runs, over an entity holding 6 rows, an
  unbounded query and separately `SELECT … LIMIT 6`
- **THEN** both are executed under the bound of 5 and both fail naming 5, because the result exceeds the
  cap — the explicit `LIMIT 6` is not rejected for its literal but for the size of its result

#### Scenario: REST keeps the shared governance

- **WHEN** the same unbounded statement is sent to `POST /v1/queries/execute-sql` over an entity holding
  more than 100 rows
- **THEN** it succeeds and returns the shared default of 100 rows, unchanged by the Flight cap

#### Scenario: REST still rejects an oversized explicit limit

- **WHEN** a client sends `SELECT project_id FROM dial_usage_log LIMIT 50000` to
  `POST /v1/queries/execute-sql`
- **THEN** it fails with the shared page-limit error naming 50000 and 1000 — the Flight clamp does not
  apply to REST

#### Scenario: Composite statement streams under the same cap

- **WHEN** a client runs `SELECT a.project_id, b.rate FROM dial_usage_log a JOIN rate_analytics b ON a.response_id = b.response_id` via Flight with no `LIMIT`
- **THEN** `getFlightInfo` reports the two result columns with their Arrow types, the stream is bounded
  by `flight.max-rows` with the same truncation probe as a single-entity statement, and the rows are
  streamed

#### Scenario: Composite statement failures map like single-entity ones

- **WHEN** a client runs a join whose `ON` carries no equality, or a correlated subquery, via Flight
- **THEN** `getFlightInfo` fails with `INVALID_ARGUMENT` carrying the translator's message, and nothing
  is executed

#### Scenario: Set-operation statement streams under the same cap

- **WHEN** a client runs `SELECT model FROM dial_usage_log UNION ALL SELECT model FROM rate_analytics` via
  Flight with no `LIMIT`
- **THEN** `getFlightInfo` reports the single result column with its Arrow type, the stream is bounded by
  `flight.max-rows` with the same truncation probe applied to the combined result, and the rows are
  streamed

#### Scenario: Streaming mode streams every row

- **WHEN** `flight.max-rows` is `-1`, `flight.batch-rows` is 2, and a client runs
  `SELECT project_id FROM dial_usage_log` with no `LIMIT` over an entity holding 7 rows
- **THEN** all 7 rows are streamed in four record batches of at most 2 rows each, followed by stream completion,
  and no error is raised

#### Scenario: Streaming mode runs an explicit limit as written

- **WHEN** `flight.max-rows` is `-1` and a client runs
  `SELECT project_id FROM dial_usage_log ORDER BY project_id LIMIT 1000001 OFFSET 2` over an entity holding 7 rows,
  and separately the same statement with `LIMIT 3`
- **THEN** the first streams 5 rows and the second 3, with no probe row and no truncation error

#### Scenario: Streaming mode does not cut a heavy projection at the default page

- **WHEN** `flight.max-rows` is `-1` and a client runs, with no `LIMIT`, a statement projecting
  `"dial_usage_log_payload.request_body"` over an entity holding more than 100 rows
- **THEN** every row is streamed, not the shared default page of 100

#### Scenario: Streaming mode streams a composite and a set-operation statement

- **WHEN** `flight.max-rows` is `-1` and a client runs, with no `LIMIT`, a join of `dial_usage_log` and
  `rate_analytics`, and separately a `UNION ALL` of the two
- **THEN** each stream delivers every row its statement produces, with no cap applied to the outermost block

#### Scenario: A Flight statement runs under the Flight time ceiling

- **WHEN** `flight.stream-timeout` is longer than the query budget's wall-clock ceiling, and a statement
  whose execution takes longer than the query budget's ceiling but less than `flight.stream-timeout` runs via
  Flight in capped mode, and separately via `POST /v1/queries/execute-sql`
- **THEN** the Flight stream completes, while the REST call is refused with `query_budget_exceeded`

#### Scenario: A Flight statement past the Flight time ceiling is refused

- **WHEN** a Flight statement, in either mode, runs longer than `flight.stream-timeout`
- **THEN** the stream fails with `INVALID_ARGUMENT` naming `flight.stream-timeout` and its configured value, not
  `query.budget.*`, and does not signal completion

#### Scenario: A streamed heavy read over too large a window is refused

- **WHEN** `flight.max-rows` is `-1` and a statement with no `LIMIT` projects a heavy payload column over a
  window whose payload read exceeds the memory ceiling
- **THEN** the stream fails with `INVALID_ARGUMENT` naming the memory ceiling and `query.budget.*`, not
  `flight.stream-timeout`, and does not signal completion

### Requirement: Flight streams the completed value of a computed field

A Flight SQL statement SHALL accept and refuse the computed fields `"dial_usage_log_payload.request_body_full"` and
`"dial_usage_log_payload.request_body_rebuild"` exactly as `POST /v1/queries/execute-sql` does (see the
sql-query-translation capability, "Computed fields are projection-only in SQL"); a refusal SHALL map to the gRPC
status the endpoint maps every translation refusal to. `getFlightInfo` SHALL advertise both as nullable `Utf8`, and
the `doGet` stream SHALL deliver the completed value the JSON endpoint returns for the same statement — the rebuilt
body's JSON text and the status string — and an Arrow null where that value is `NULL`.

In capped mode the rebuild SHALL run under the bounds of the data-sync capability ("A rebuilt request body is
readable beside the stored one") for the whole statement, whose rows may number up to `flight.max-rows`: a statement
whose chains exceed those bounds SHALL stream the rows it could not complete as `partial`, never fail for that
reason, and SHALL NOT raise its own bounds.

In streaming mode each **group** of rows read from ClickHouse SHALL be one read for those bounds (a group goes out as
one record batch, or as several when it reaches `flight.batch-max-bytes`). A group ends at `flight.batch-rows` rows or
once its rows are estimated at `query.stream.group-max-bytes` (8 MiB by default), whichever comes first, and can be
larger than that estimate (see "A streamed result is paced by its client and ends with it"); because a rebuilt body
does not exist when its row is read, a stream projecting `request_body_full` SHALL count each row as no less than the
average completed row last measured and SHALL hold up to `query.stream.rebuilt-group-start-rows` rows (16 by default)
in a group until that average has been measured, which a stream projecting `request_body_rebuild` alone SHALL NOT do.
Every group SHALL be completed before any of it is sent, the bounds SHALL apply to each group afresh, and the group's
rebuild statements SHALL run once its rows have been read, while the row statement stays open, under what is left of
`flight.stream-timeout`. A group whose chains exceed the bounds SHALL stream the rows it could not complete as
`partial`, and SHALL NOT fail the stream for that reason. A stream projecting a computed field SHALL run at most one
rebuild statement at a time beside its row statement.

#### Scenario: The rebuilt body streams as Utf8

- **WHEN** a client runs `SELECT trace_id, "dial_usage_log_payload.request_body_full",
  "dial_usage_log_payload.request_body_rebuild" FROM dial_usage_log WHERE trace_id = 'trace-0001' LIMIT 1` via
  Flight SQL
- **THEN** getFlightInfo advertises both fields as `Utf8`, and the stream's cells equal the values
  `/v1/queries/execute-sql` returns for the same statement

#### Scenario: A large stream degrades to partial rows

- **WHEN** a Flight statement in capped mode projects `"dial_usage_log_payload.request_body_full"` over more delta
  rows than `QUERY_REQUEST_BODY_REBUILD_MAX_ANCESTORS` lets one read resolve
- **THEN** the stream completes, the rows whose chains were resolved carry `rebuilt`, and the rest carry their stored
  body and `partial`

#### Scenario: A streamed result completes each group under fresh bounds

- **WHEN** `flight.max-rows` is `-1` and a statement projects `"dial_usage_log_payload.request_body_full"` over more
  delta rows than `QUERY_REQUEST_BODY_REBUILD_MAX_ANCESTORS` lets one read resolve, spread over groups each of
  whose chains fit within the bounds
- **THEN** every row of every group carries `rebuilt`, and the stream completes

#### Scenario: A group past its bounds streams partial rows

- **WHEN** `flight.max-rows` is `-1`, `QUERY_REQUEST_BODY_REBUILD_MAX_ROUNDS=1`, and one group holds a row whose
  chain is longer than its hint covers
- **THEN** that row streams its stored body and `partial`, the other groups are unaffected, and the stream
  completes

### Requirement: A streamed result is paced by its client and ends with it

In streaming mode a statement's `doGet` stream SHALL read rows from ClickHouse as ClickHouse produces them — the
statement SHALL NOT ask ClickHouse to hold its result until the query ends — in groups, and send each group in Arrow
record batches bounded by `flight.batch-max-bytes`, without ever holding the whole result in memory, on ADAS or on
ClickHouse. A group SHALL end at `flight.batch-rows` rows or once its rows are estimated at
`query.stream.group-max-bytes` (8 MiB by default), whichever comes first; a row that would take a group's estimate past
that size SHALL start the next group. Rows SHALL never be split or reordered. The estimate is taken from the values as
read (a string by its length in characters, a byte array by its length, an array, tuple or map by its elements, any
other value a small fixed size), not from the bytes sent, and a group can be larger than it: a single row estimated
above that size SHALL be a group of its own, and text outside ASCII takes more bytes than it has characters. A rebuilt
body (`request_body_full`) does not exist when its row is read, so for a statement projecting one each row SHALL count
as the larger of its own size as read and the average completed row last measured, and until that average has been
measured a group SHALL hold up to `query.stream.rebuilt-group-start-rows` rows (16 by default) whatever they rebuild
to. Both properties apply to streamed CSV exports as well; each SHALL be at least 1, or startup fails naming it. The
average is the latest completed group's, over its rows that have a body; a group with none measures nothing
(see the data-sync capability, "A rebuilt request body is readable beside the stored one"). A later group is therefore
larger than the estimate when its rows rebuild to more than that average. A statement projecting no rebuilt body,
`request_body_rebuild` alone included, SHALL do neither. A streamed statement SHALL carry its own query id,
`adas-query-stream-{uuid}`, so it can be found in `system.query_log` and stopped. A sort SHALL spill to disk at the
query budget's spill threshold rather than being refused at the memory ceiling, as an aggregation already does.
Catalog metadata statements are unaffected.

Before sending each batch the server SHALL wait until the client can accept it, and SHALL NOT consume further rows
from ClickHouse while it waits, so a slow client slows the query rather than growing server memory. A wait that
outlasts what is left of `flight.stream-timeout` SHALL fail the stream as the ceiling does. A client that reads
nothing for 20 seconds SHALL lose its stream: the server SHALL end it with `DEADLINE_EXCEEDED`, never with completion,
drop the statement and release the permit, so a result left unread cannot hold a `flight.max-concurrent-streams`
permit. The status is not the budget's `INVALID_ARGUMENT`, because the statement is not at fault. The 20 seconds sit
below the HTTP send timeout (`http_send_timeout`, 30 seconds by default) after which ClickHouse itself drops a
statement whose reader stopped reading. Because nothing is read from ClickHouse while a group is sent, a client has to
take each group within that timeout or lose its stream; groups are kept to about `query.stream.group-max-bytes` where
their size can be estimated (see above), so a deployment whose clients read slowly can lower that property. The
server reads nothing while
it rebuilds a group either, so a group whose rebuild outlasts that timeout SHALL end the stream with an error too.

A client that cancels the call or disconnects SHALL stop the stream: the server SHALL send nothing further, release
its `flight.max-concurrent-streams` permit, and close the per-request allocator. It SHALL also stop the statement's
ClickHouse query within seconds, whether before the first batch (while ClickHouse is still computing) or after it,
by killing it by its query id on the replica running it. Killing it requires the read user to hold
`SELECT ON system.processes`. The same SHALL hold for every ClickHouse statement a Flight call has in flight, in
either mode: the statement of capped mode, which is read whole, and a request-body rebuild statement. Once a call is
cancelled the server SHALL start no further statement for it, and SHALL send its client no error.

Without that grant the kill SHALL be logged as refused. A streamed statement that is sending rows SHALL still stop,
because the server drops its connection. A statement the server is waiting on with no response to drop SHALL run
on, and keep the call's permit, until it answers or reaches its ceiling: a streamed statement that has sent nothing
yet, any statement of capped mode, and a request-body rebuild statement. The documentation SHALL therefore name the
grant as needed wherever Flight is enabled.

A stream that fails after its first batch — a ClickHouse error, a budget ceiling, an unreachable replica — SHALL end
with the status the error maps to and SHALL NOT signal completion. The batches already delivered stay delivered,
and a client SHALL treat a stream that ended without completion as incomplete. A failure ClickHouse reports partway
through its response SHALL end the stream with an error, never be read as the end of the result: no byte of the
error ClickHouse writes into the body SHALL reach the client as row data, and the error SHALL keep its ClickHouse
code, so a budget ceiling reached mid-stream is reported as that ceiling (a wall-clock one naming
`flight.stream-timeout`) and a failure ClickHouse decided is not reported as ClickHouse being unreachable. A response
that names no tag for such an error (no `X-ClickHouse-Exception-Tag` header: a server too old to send it, or a proxy
that drops it) SHALL be refused with `UNAVAILABLE` before any row is sent, because its error could
not be told from rows. A
connection to ClickHouse that breaks partway through the response SHALL be reported as ClickHouse being unavailable,
not as a rejected statement, and a failure that is not a ceiling SHALL keep its own status however long the stream
has run. A stream
that ends early for any reason — cancelled, out of time, or failed in the service — SHALL drop its connection to
ClickHouse rather than read the rest of the result. The re-run on the primary replica (see the clickhouse-replication
capability) SHALL happen only while no batch has been sent, and a call already cancelled SHALL send no statement.

#### Scenario: A slow client does not grow server memory

- **WHEN** `flight.max-rows` is `-1` and a client reads a stream of many batches but pauses before reading each
  one
- **THEN** the server sends each batch only once the client can accept it, the per-request allocator never holds
  more than one batch's memory, and the stream completes once the client has read every batch

#### Scenario: A group of heavy rows ends at the byte cap

- **WHEN** `flight.max-rows` is `-1`, `query.stream.group-max-bytes` is at its default of 8 MiB, and a statement's rows
  are each estimated at about 1 MiB, with one row among them estimated above 8 MiB
- **THEN** each group the server reads before sending holds about eight rows rather than `flight.batch-rows`, the row
  above 8 MiB is a group of its own, and the stream delivers every row complete and in statement order

#### Scenario: An invalid group size fails startup

- **WHEN** the service starts with `QUERY_STREAM_GROUP_MAX_BYTES=0` or `QUERY_STREAM_REBUILT_GROUP_START_ROWS=0`
- **THEN** startup fails, naming the setting

#### Scenario: A cancel after the first batch stops the query

- **WHEN** `flight.max-rows` is `-1` and a client cancels a stream after reading its first batch
- **THEN** the statement's query is no longer running in ClickHouse within seconds, no further batch is sent, and
  the concurrency permit and the per-request allocator are released

#### Scenario: A cancel before the first batch stops the query

- **WHEN** `flight.max-rows` is `-1`, the read user holds `SELECT ON system.processes`, and a client cancels a stream
  while ClickHouse is still computing a slow statement and no batch has been sent
- **THEN** the statement's query is no longer running in ClickHouse within seconds, and the concurrency permit and
  the per-request allocator are released

#### Scenario: A client that stops reading loses its stream

- **WHEN** `flight.max-rows` is `-1` and a client reads the first batches of a result larger than the transport's
  buffers, then reads nothing for 20 seconds
- **THEN** the stream ends with `DEADLINE_EXCEEDED`, does not signal completion, and the concurrency permit is
  released

#### Scenario: A cancel stops a capped-mode statement

- **WHEN** `flight.max-rows` is a positive cap, the read user holds `SELECT ON system.processes`, and a client
  cancels a call while ClickHouse is still computing its statement
- **THEN** the statement's query is no longer running in ClickHouse within seconds, no error is sent, and the
  concurrency permit is released

#### Scenario: A cancelled call starts no further statement

- **WHEN** a call is cancelled and the service is about to send a statement for it, a streamed one, one read whole,
  or a request-body rebuild statement
- **THEN** the statement is not sent

#### Scenario: A connection broken partway through a response is an outage

- **WHEN** the connection to ClickHouse is reset, or the response body ends before its last chunk, while a streamed
  result is being read
- **THEN** the stream ends with `UNAVAILABLE`, not `INVALID_ARGUMENT`

#### Scenario: A refused kill is logged, not fatal

- **WHEN** a client cancels a stream whose row statement is sending rows, with no rebuild in progress, and the
  read user lacks `SELECT ON system.processes`
- **THEN** the refusal is logged, the stream is released as for any cancel, and no error reaches another caller

#### Scenario: Without the grant a computing statement keeps its permit

- **WHEN** the read user lacks `SELECT ON system.processes` and a client cancels a call while the server waits on
  a statement with no response to drop: a streamed statement that has sent nothing yet, a statement of capped mode,
  or a request-body rebuild statement
- **THEN** the refusal is logged, and the concurrency permit is released only when that statement answers or
  reaches `flight.stream-timeout`

#### Scenario: A failure after the first batch ends with an error

- **WHEN** `flight.max-rows` is `-1` and a statement fails in ClickHouse after the stream has delivered batches
- **THEN** the stream ends with the mapped error status, does not signal completion, and its query is no longer
  running

#### Scenario: A response without the exception tag is refused

- **WHEN** `flight.max-rows` is `-1` and ClickHouse's response to a streamed statement carries no
  `X-ClickHouse-Exception-Tag` header
- **THEN** the stream fails with `UNAVAILABLE` naming the header and the supported ClickHouse version, and no row is
  sent

#### Scenario: A mid-response failure is never read as the end of the result

- **WHEN** ClickHouse fails a streamed statement after it has sent rows, over a fixed-width column and over a
  string column
- **THEN** the read raises an error in both cases, rather than ending as though the result were complete
- **AND** every row delivered before the error is a row the statement produced — none is decoded from the error text
- **AND** the error is reported as ClickHouse failing the statement, not as ClickHouse being unreachable

#### Scenario: A timeout reached mid-stream keeps its code

- **WHEN** a streamed statement reaches its wall-clock ceiling after it has sent rows
- **THEN** the error carries ClickHouse's `TIMEOUT_EXCEEDED` code, so it is reported as the ceiling it is

#### Scenario: A stream ended early does not read the rest of the result

- **WHEN** a streamed read stops after its first row, the service having failed or given it up, over a statement whose
  result is far larger than what was read
- **THEN** the read returns within seconds and the statement is no longer running in ClickHouse

#### Scenario: A call cancelled before its statement is sent sends none

- **WHEN** a client cancels a streaming-mode call before its statement has been sent
- **THEN** no statement is sent, nothing is streamed, and the concurrency permit is released

#### Scenario: A client paused past ClickHouse's send timeout ends with an error

- **WHEN** `flight.max-rows` is `-1` and a client stops reading a stream for longer than ClickHouse's HTTP send
  timeout
- **THEN** the stream ends with an error status and does not signal completion

#### Scenario: A replica failure before the first batch re-runs on the primary

- **WHEN** `flight.max-rows` is `-1` and a statement routed to a non-primary replica cannot connect to it
- **THEN** the statement is executed on the primary, and the stream delivers every row from there
