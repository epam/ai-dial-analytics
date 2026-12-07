## Context

See proposal.md for the motivation. The current state that shapes the approach:

- **The CSV endpoints materialize.** `QueryCsvController` calls `StructuredQueryService.execute` (DSL) or
  `SqlStatementRunner.run` (SQL), gets a `QueryResultPage` holding every row, and returns a `ResponseEntity<byte[]>`
  built by `CsvResultWriter.write`. The service applies `StructuredQueryBuilder.DEFAULT_LIMIT` (100), `MAX_LIMIT`
  (1000) and the query budget.
- **The streaming read exists and is transport-neutral.** `StructuredQueryService.stream(StructuredQuery |
  CompositeQuery, Duration timeout, int batchRows, BatchSink sink)`:
  - renders the outermost page as stated (`StructuredQueryBuilder.UNBOUNDED_LIMIT`), reads rows as ClickHouse
    produces them, completes computed fields per group, and hands each group to the sink. It takes no total count;
  - re-runs on the primary replica only while no group has reached the sink;
  - is guarded by `ExceptionBlockGuard` and `StreamedResponses`, which take ClickHouse's mid-response error block out
    of the data and refuse a server that sends no `X-ClickHouse-Exception-Tag`;
  - is stopped by `QueryCancellation`, which kills every statement of a call by query id. The kill needs the read
    user's `SELECT ON system.processes` grant.
- **Its time ceiling carries Flight's name.** It is built by `QueryBudget.flight(budget, timeout)`, and
  `QueryBudget.translate` names `flight.stream-timeout` for every budget built that way. The logic is not Flight's.
- **The sink receives rows only.** `BatchSink.batch(List<Map<String, Object>>)` gets no column names; they are
  computed inside the executor. The SQL endpoint has them from its plan (`SqlTranslation.columns()`,
  `SqlCompositeTranslation.columns()`); the DSL endpoint has no other source.
- **The DSL endpoint has no planning step of its own.** The builder pass that finds an unknown field or a hidden
  column runs inside `execute` or `stream`. `StructuredQueryService.validate` checks at the 1000-row maximum, so it
  cannot vouch for a streamed request.
- **Unbounded rendering.** `ReadShaping.governedPage` under `UNBOUNDED_LIMIT` renders an offset page only when its
  limit is positive, so a DSL request with no `page` renders no `LIMIT`. A DSL cursor page is refused by the builder
  in every mode. An `INFORMATION_SCHEMA` statement is answered from the catalog, unpaged, in memory.
- **The connection pool.** The ClickHouse client's pool is client-v2's default, 10 connections per client; nothing
  sets it. A request that finds no free connection waits, times out and is retried as a transport fault, which
  shows as a 503 on unrelated reads. `KILL QUERY` borrows from the same pool. `ClickHouseClients.builder` is static
  and sees only `ClickHouseProperties`.
- **The HTTP side.** REST has no concurrency gate (Flight has `FlightStreamGate`, a fail-fast semaphore). The server is
  embedded Tomcat on Spring MVC, with no async request handling, virtual threads or response compression configured.
  `DefaultExceptionHandler` turns an exception into an `ErrorView` body; on a committed response it cannot change the
  status, and whatever it writes lands after the CSV rows. Over HTTP/1.1 the only way to report a late failure is to
  end the connection without the final chunk. A blocking servlet thread waiting on ClickHouse is not told that its
  client went away; it learns only when a write fails.
- **ClickHouse drops a stalled reader.** A statement whose reader stops reading is dropped after `http_send_timeout`
  (30 s by default).

## Goals / Non-Goals

**Goals:**

- One streaming path for both CSV endpoints, used only in streaming mode, built on the existing streaming read.
- Memory per export bounded by one group of rows, independent of the result size.
- Every failure before the first byte stays an `ErrorView`; a failure after it never looks like a complete file.
- A client that disconnects mid-download stops its ClickHouse statement.
- All other governance unchanged: validation, the function catalog, sensitive-column hiding, row policies, `final`
  deduplication, the memory budget, join rules, table access control. The CSV format unchanged.

**Non-Goals:**

- Streaming on the JSON endpoints, a per-request opt-in or opt-out, and a configurable positive row cap for CSV.
- Any change to how bodies are read. As on Flight, a request with no limit that projects a heavy column joins it
  over its whole window and can be refused with `query_budget_exceeded`; a stated limit keeps late materialization.
- Resuming a broken download, range requests, response compression, and telling the client the row count in advance.

## Decisions

### Stream on the request thread through the existing streaming read

The controller calls `StructuredQueryService.stream` and writes CSV records to the servlet output stream from the
`BatchSink`. The blocking write is the backpressure: while it blocks, the executor reads nothing more from
ClickHouse, and ClickHouse blocks on its own socket write. The security context, caller values and tracing stay on
the thread that already holds them. It costs one Tomcat worker thread per export, bounded by the concurrency limit.

- *Rejected: Spring `StreamingResponseBody`.* The body is written on an async executor and the response is committed
  before the query starts, so a failure before the first row could no longer be an `ErrorView`. It also needs an async
  timeout and an executor configured, and the security context carried over.
- *Rejected: pass ClickHouse `FORMAT CSV` through.* ClickHouse's rendering differs from the JSON value the spec
  requires in each cell, and computed fields could not be completed. Flight rejected `ArrowStream` for the same
  reasons.
- *Rejected: a raised cap, materialized.* Memory grows with the cap, and it is still a cap.

### A server-wide boolean switch, `query.csv.streaming`

CSV has no row-cap property today (it shares the JSON limits), so a boolean says what the mode is. A configurable
positive cap would add a second mode nobody asked for, with a heap cost that grows with the cap. Every CSV client
gets streaming once it is on, the UI included. The maintainers accepted that a request with no limit then returns the
whole result instead of 100 rows.

- *Rejected: `QUERY_CSV_MAX_ROWS` with `-1`, spelled like Flight.* It invites the positive cap.

### `include_total` is ignored in streaming mode

No count is taken and no `X-Total-Count` header is sent, and the request is not refused. A client that sends the body
it ran on `execute` keeps working. Capped mode keeps the header.

### Its own ceiling and its own gate

`query.csv.stream-timeout` (default `1h`, the same number as `FLIGHT_STREAM_TIMEOUT`) is the wall-clock ceiling of a
streamed export and of the rebuild statements it triggers, each under what is left. Capped mode keeps the 20 s
budget: on Flight the new ceiling also replaced the budget in capped mode, here it does not, so nothing changes for a
deployment that leaves streaming off. `query.csv.max-concurrent-streams` (default `4`) is a fail-fast semaphore,
separate from Flight's, released in `finally`. A refused request is HTTP 429 with a new `ErrorView` code.

### Order of checks: plan, slot, then the builder pass

Spring reads each endpoint's body and runs its bean validation before the controller method, so a malformed body is a
400 whatever the slots. `execute-sql-csv` then plans the statement, as today; planning reads the catalog, never
ClickHouse, so it happens before a slot is taken, and an `INFORMATION_SCHEMA` statement takes none. The builder pass
then runs inside the streaming read, after the slot, on both endpoints. With every slot taken, a request that would be
a 400 for a reason the builder finds is a 429. This is Flight's order. No second validation pass is added to make the 400 win, since
`validate` checks against the 1000-row maximum and would refuse what streaming accepts.

### `stream` hands out the output column names before the first group

The header record can then be written for a DSL result, an empty one included. Flight ignores the names. The SQL
endpoint could take them from its plan, but one source for both endpoints keeps them from disagreeing. This is one of
two changes to the streaming read; the other is the cap on a group's estimated size (see "Decided in
implementation").

### Nothing is written before the first group

Until the first group arrives or the statement ends the response is uncommitted, so a validation error, a budget
refusal, an unavailable ClickHouse or a saturated gate is an `ErrorView` with its usual status, and the re-run on the
primary can still happen. Then: status 200, the same `Content-Type` and `Content-Disposition` as today, no
`Content-Length`, the header record, and each group's records as it arrives. `CsvResultWriter` gains an incremental
form (header record, then records per group) that renders cells exactly as `write` does; `write` stays for capped
mode.

### A failure after the first byte ends the connection incomplete

The download must fail on the client: the connection ends without the response being completed, never a clean end
and never `ErrorView` text after CSV rows. `DefaultExceptionHandler` must not write into a committed CSV response.
The failure is logged with the rows already sent, its message on the SQL logger only, as on Flight. A JVM `Error` is
logged whole and ends the export the same way. It is not rethrown: the response ends incomplete either way, and a
rethrown `Error` would only be logged again on its way out.

### Cancellation by failed write

A client that disconnects makes the next write fail. The export stops, its statements are killed through
`QueryCancellation`, and the slot is freed. Nothing is reported, since nobody is listening. A client that stops
reading without disconnecting loses its stream when the server's blocked write times out (see "Decided in
implementation"). A client that disconnects before the first row is not noticed until a row is written or the
ceiling passes; it holds its slot meanwhile. This is accepted: the alternative, polling the socket from another
thread while ClickHouse computes, has no servlet API.

### The connection pool grows with the stream limits

Each stream holds one ClickHouse connection for its whole length, and a second briefly per group when it projects a
computed field. The pool is sized `10 + 2 × (flight.max-concurrent-streams + query.csv.max-concurrent-streams)`,
counting each limit only when its surface is enabled, so that with every admitted stream running other reads still
have 10; the pool is shared and reserves nothing. No new property.

### Decided in implementation

The items the design left open (group 1 of tasks.md):

- **Ending a committed response.** Tomcat closes a committed response without its final chunk, and includes no error
  page, only for an exception whose root cause is its `ClientAbortException`; for any other exception it includes the
  error page after the records. That exception cannot leave the controller: Spring MVC's
  `DefaultHandlerExceptionResolver` answers it as a disconnected client, and the response then completes cleanly, which
  the real-socket test showed before the mechanism below replaced it. So the export, on a failure after its first
  byte, logs it, marks the request and returns normally, and `CsvIncompleteResponseFilter`, a filter outside Spring MVC
  with no filter around it that catches exceptions, throws `ClientAbortException` once the request has passed through
  Spring MVC. No exception resolver sees the failure, so `DefaultExceptionHandler` writes nothing into the response, and the client's read of the body fails.
- **Write timeout.** Measured on a local setup: a client that stops reading holds its export until the server's
  blocked write times out, Tomcat's connection timeout, whose code default is 60 seconds (Spring Boot leaves it unset
  unless `server.tomcat.connection-timeout` is set). ClickHouse's 30-second send timeout drops the statement sooner, but
  the thread blocked in the write learns of it only when the write ends. 60 seconds is kept: it is short beside the
  ceiling a disconnect before the first row already holds a slot for, and the connection timeout is server-wide, so
  lowering it would change every endpoint's read and keep-alive timeouts.
- **Group size.** Up to 1024 rows, Flight's default `flight.batch-rows`, so the per-group rebuild bounds read alike
  on both surfaces; an internal constant. A group also ends once its rows are estimated at
  `query.stream.group-max-bytes` (8 MiB by default; next item).
- **Groups are capped by estimated size too, on both surfaces.** The shared streaming read takes nothing from
  ClickHouse while the sink hands a group to its client, and ClickHouse drops a statement whose reader takes nothing
  for its `http_send_timeout` (30 s by default). A group of 1024 rows carrying rebuilt request bodies can be on the
  order of a hundred MiB, which a client on a slow link cannot take in that time, so it can lose its stream although
  it never stops reading. So a group ends at its row bound or once its rows are estimated at
  `query.stream.group-max-bytes` (8 MiB by default), whichever comes first; a row that would take the estimate past
  the cap starts the next group. Rows are never split or reordered. The cap is a property of the shared read, one for
  both surfaces, and so is the start-rows limit below (`query.stream.rebuilt-group-start-rows`, 16 by default): the
  right sizes depend on how fast a deployment's clients read and how large its conversations are, which no constant
  fits. Neither reuses a Flight property: `flight.batch-rows` stays the row bound and `flight.batch-max-bytes` keeps
  its meaning, the Arrow record batch flush. The estimate is taken from the values as read (text by its length in
  characters, a byte array by its length, a container by its elements, anything else a small fixed size); it is
  cheap, and it is not the bytes sent. So it keeps groups to about the cap where their size can be estimated, and
  bounds nothing: a single row estimated above the cap is a group of its own, text outside ASCII or
  CSV quoting takes more bytes than it has characters, and rebuilt bodies are sized as below.
  - *The average last measured and small groups until then, for rebuilt bodies only.* A rebuilt body does not exist
    when its row is read: the stand-in cell carries only the row's own stored part, often a small delta. So for a
    statement projecting `request_body_full` each row counts as the larger of its own size as read and the average
    completed row last measured, and until one has been measured a group holds up to
    `query.stream.rebuilt-group-start-rows` rows (16 by default) whatever they rebuild to. The average is the latest completed group's estimate over its rows that have a body. A later group is larger
    than the estimate when its rows rebuild to more than that average. A statement projecting no rebuilt body,
    `request_body_rebuild` alone included, pays neither: its rows are whole when read. Light rows are read in groups
    of the row bound as before.
  - *Rows with no body are left out of the average.* A row with no payload row completes to `NULL`. Averaged in, a
    group of such rows alone would bring the average down to the light columns, and the delta rows after it would
    fill the row bound and complete to on the order of a hundred MiB. So such a group measures nothing: the earlier
    average stays, or, before any, the start-rows limit. The cost is that a long run of rows with no body before the
    first body is read that many rows at a time (16 by default); such a group runs no rebuild statement.
  - *What the average cannot see.* It is a guess from the rows already read, so it is wrong where the rows change.
    A group whose rows all ended `partial` completes to their stored deltas and brings the average down, and so does
    a run of short single-turn requests; the first group of long conversations after either fills more rows than its
    size allows and is larger than the estimate. The group after it is sized by what that one measured. Leaving
    `partial` rows out would need the rebuild to hand each row's outcome back to the streaming read, which it does
    not, and no rule over earlier groups predicts a change in the data itself.
  - *Why not the ratio a group grew by.* Weighing the next group's rows by how much the previous group grew on
    completion fails on a common shape: a group of rows stored whole grows by nothing, and the small delta rows after
    it then fill the row bound and complete to on the order of a hundred MiB. A rebuilt body is the row's own part plus
    its conversation's history, so its size does not scale with the stored part; the average completed row is the
    better guess, and it does not collapse after a group of rows stored whole.
  - *The cost: more rebuild statements.* Each group is one read for the rebuild, with nothing kept between groups, so
    a stream of heavy rebuilt bodies now runs a rebuild per small group where it ran one per 1024 rows, and ancestors
    shared by rows of different groups are read once per group. The stream is slower and reads more from ClickHouse
    in total; in exchange each group is one a client can take within the send timeout.
- **Ceiling.** `QueryBudget.withTimeout(budget, timeout, timeoutProperty)` builds a stream's ceiling;
  `QueryBudget.flight` is that with `flight.stream-timeout`. `StructuredQueryService.stream` takes the property to
  name.
- **A refusal names the property that sets the ceiling it exceeded.** A stream's timeout refusal names its timeout
  property alone (`flight.stream-timeout` or `query.csv.stream-timeout`), and a memory refusal names
  `query.budget.*` alone; the REST and DSL surfaces, which have no timeout of their own, name `query.budget.*` for
  both. Naming the timeout property beside `query.budget.*` on a memory refusal points an operator at a setting that
  has nothing to do with memory. `ClickHouseBudget.translate` already knows which ceiling it matched, so it hands that
  on (`ClickHouseBudget.Ceiling`) rather than the caller reading the phrase; its two-argument form, which the pipeline
  budgets use, is unchanged, and so are their messages.
- **Incomplete exports are counted.** An export that fails after its first byte has sent `200`, so the access log and
  `http.server.requests` record it as a success. `CsvStreamer` counts each one once on
  `query.csv.stream.incomplete`, tagged `reason` `client` (the client left or stopped reading) or `failure` (anything
  else), after marking the response to end incomplete, so a failing meter cannot leave the response to complete
  cleanly.
- **Column names.** `BatchSink` gains a default `columns(List<String>)` method, called once with the output column
  names before the statement is sent, for an empty result too. Flight's sinks, lambdas, ignore it.
- **`OFFSET` with no `LIMIT`.** Rendered under `UNBOUNDED_LIMIT` as a bare `OFFSET`, returning every row after it, on
  both endpoints, as on a streamed Flight result.
- **429 code.** `csv_stream_limit_reached`.
- **Pool size.** `ClickHouseClients.readConnections(...)` computes it; `ClickHouseClientWrapper` takes
  `FlightProperties` and `QueryCsvProperties`, sizes the primary's read client and hands the size to the replica read
  clients `ClickHouseTopology` builds. The writer clients keep client-v2's default.
- **Upper bound on the stream timeout.** `query.csv.stream-timeout` refuses a value above 36500 days, as
  `flight.stream-timeout` does, so the two stream ceilings share one rule.
- **Mode switch.** The streaming components (`CsvStreamer`, `CsvIncompleteResponseFilter`) exist only with
  `query.csv.streaming=true`; the controller runs capped mode, its code unchanged, when they are absent.

## Risks / Trade-offs

- **A client that buffers the whole response holds the whole export.** A server-side relay that passes the file on
  as one buffer, or a browser `blob()`, holds every row. → Documented: with streaming on such a client should pipe the
  response through, or keep stating a limit. A relay that buffers still reports a broken export correctly, because
  its own read of the upstream body fails; a relay that pipes must pass the broken connection on, not end its own
  response cleanly.
- **A proxy that buffers or times out the response breaks streaming.** → The proxy note in the docs: allow a
  response that starts late and runs long, and do not buffer it whole.
- **A disconnect before the first row is not noticed.** → The statement runs until it produces a row or reaches
  `query.csv.stream-timeout`, holding its slot. Operators tune the ceiling and the limit.
- **Saturation can hide a 400.** → Accepted for Flight's order; the 429 is retryable and the 400 follows on retry.
- **Each export holds a Tomcat worker thread for its whole length.** → Bounded by
  `query.csv.max-concurrent-streams`, far below Tomcat's default thread pool.
- **The kill needs a grant.** A CSV export kills only from a failed write, so the grant matters only for a row
  statement that has sent rows and is computing its next block when its client goes: without
  `SELECT ON system.processes` it runs on until it next sends rows or reaches `query.csv.stream-timeout`. A statement
  writing rows stops anyway, its connection dropped, and rebuild statements run before the write, so none is in flight
  when it fails. → Documented as needed wherever CSV streaming is on, as for Flight.
- **A request with no limit over a heavy column is refused** where a capped request returned 100 rows. → Accepted and
  documented; stating any limit restores late materialization.

## Migration Plan

- No data migration. `QUERY_CSV_STREAMING` defaults to `false`, so a deployment moves to streaming only when its
  operator sets it, and nothing changes on upgrade.
- To turn it on: grant `SELECT ON system.processes` to the read user, check that the proxy in front of the HTTP port
  passes a long, late-starting response through unbuffered, and check that CSV clients pipe the response.
- The release's upgrade guide, `docs/release-0.24-upgrade.md`, says all three.
- Rollback: unset `QUERY_CSV_STREAMING`. Nothing is stored. The previous version ignores the `query.csv.*` variables.
