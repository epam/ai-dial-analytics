## Context

See proposal.md for the motivation. The current state that shapes the approach:

- **The whole result sits in the heap.** `StructuredQueryExecutor.materialize` reads through
  `ClickHouseClientWrapper.query`, which calls `client.queryAll` and collects every row into a
  `List<Map<String, Object>>`. The composite path (`executeComposite` → `run`) does the same.
  `AdasFlightSqlProducer.streamQuery` then hands that list to `ArrowBatchWriter.drain`, which flushes a batch at
  `flight.batch-rows` rows or `flight.batch-max-bytes` of allocator memory.
- **ClickHouse also holds the whole result.** client-v2 0.9.8 `queryAll` and `queryRecords` both force
  `wait_end_of_query=1` (`Client.java`, "we rely on the summery"), so ClickHouse buffers the entire result and
  sends nothing until the query has finished. `Client.query(sql, settings)` leaves the setting at its default of
  `0`, and its `newBinaryFormatReader(response)` reads the response as it arrives.
- **NULL cells.** The reader's `readValue(index)` returns a NULL cell as `null`. A `Records` record's
  `getValues()` builds its map with `Collectors.toMap`, which throws on a null value, so it is not usable here.
- **The producer blocks the gRPC call thread.** `FlightService.doGetCustom` calls `producer.getStream`
  directly on the call's thread. gRPC delivers that call's `onReady` and `onCancel` callbacks through the same
  serializing executor, so they queue behind a blocked `getStream`. `BackpressureStrategy`'s own Javadoc limits
  it to non-blocking producers. What a blocked producer can read is state: `listener.isReady()` reads the
  transport, `listener.isCancelled()` is set from the call context's cancellation, and
  `io.grpc.Context.current().addListener` fires on cancellation from another thread.
- **Every governed outer block renders a `LIMIT`, and so does late materialization.**
  `StructuredQueryBuilder.applyPage` under `LimitPolicy.GOVERNED` always renders one (absent → 100, above
  `maxLimit` → refused). The single-entity path's `shaped` derives its late-materialization page from
  `ReadShaping.governedPage`, which also turns an absent page into 100 rows. Switching only `applyPage` would
  have left a statement with no `LIMIT` that projects a heavy or computed column cut at 100 rows by the page
  block.
- **The time ceiling counts a blocked writer.** `QueryBudget.settings(budget)` puts `query.budget.timeout` on
  every caller-supplied statement as `max_execution_time`, wall-clock.
- **Fallback assumes nothing was sent.** `ReplicaRouter.queryWithin` re-runs a user query on the primary after a
  connect failure or an unknown name. The clickhouse-replication spec allows that only before any row was sent.
- **Computed fields complete after the read.** `StructuredQueryExecutor.complete` runs the request-body rebuild
  over the whole row list, with `ComputedFieldCompleter.complete` applying the rebuild bounds once per call.

Measured on a local ClickHouse 26.8 (synthetic data):

- **Sorts don't spill by default.** A sort larger than a 2 GB `max_memory_usage` is refused
  (`MEMORY_LIMIT_EXCEEDED`) with the default settings. It is still refused with `max_bytes_before_external_sort`
  set alone. It spills and completes only with `max_bytes_before_external_sort` set *and*
  `max_bytes_ratio_before_external_sort = 0`. `GROUP BY` spills with ADAS's current
  `max_bytes_before_external_group_by`.
- **A stalled reader is dropped after 30 s.** A reader that stops reading is dropped by ClickHouse after its HTTP
  send timeout (`http_send_timeout`, default 30 s, code 209 `SOCKET_TIMEOUT`). Passing the setting as a URL
  parameter did not change that limit in the test.
- **A dropped connection doesn't stop a query that is still computing.** A query that has written nothing yet runs
  to its end after its client drops the connection, with or without `cancel_http_readonly_queries_on_client_close`.
- **A SELECT-only user can kill its own query, given one grant.** `KILL QUERY WHERE query_id = …` works for the
  query's own user once it holds `SELECT ON system.processes`. Without that grant it is refused with `ACCESS_DENIED`.
- **A failure after rows were sent leaves a cut-off body.** ClickHouse writes an
  `__exception__ … <tag> … __exception__` block into the body, then closes the connection without the closing
  chunk. With response compression on, the block sits inside the last LZ4 frame.
- **A graceful close drains the body.** httpclient5's graceful close reads the rest of a body before releasing the
  connection; `close(CloseMode.IMMEDIATE)` does not.
- **client-v2 defaults.** It has no socket read timeout (`socket_timeout` 0) and a pool of 10 connections per
  client (`max_open_connections`).

## Goals / Non-Goals

**Goals:**

- One streaming read path for single-block and composite statements, used only in streaming mode.
- Per-stream memory bounded by one group of rows plus the client library's read buffer, on ADAS and on ClickHouse.
- No ClickHouse query outlives its client longer than it takes to notice.

**Non-Goals:**

- Routing capped mode through the streaming path. Capped mode keeps `materialize`, which its probe and
  "no partial page" rule need.
- Any change to how bodies are read: no per-batch body fetch, no disk-spilling join, no move of payload columns
  into `dial_usage_log`. Each is a possible follow-up if body exports hit the memory budget.
- Passing ClickHouse `FORMAT ArrowStream` through, resuming a broken stream, splitting a result over several
  `FlightInfo` endpoints, and a server-side cancel RPC.

## Decisions

### Stream row by row through the existing pipeline

The new read is `ClickHouseClientWrapper.stream`, built on `client.query(sql, settings)` and
`client.newBinaryFormatReader(response)`. With `wait_end_of_query` left at `0`, ClickHouse sends blocks as it
produces them, and stops when ADAS stops reading. Each row is built as `materialize` builds it:
- every output column is seeded to null;
- its values are read by index with `readValue` and `normalize`d.

Rows are grouped into groups of `flight.batch-rows`, and each group goes to a sink the producer supplies. Every
type mapping, coercion and governance rule stays as it is.

- *Rejected: `queryRecords`.* It forces `wait_end_of_query=1`, and its records throw on a NULL cell.
- *Rejected: pass `FORMAT ArrowStream` through.* ClickHouse's Arrow types differ from the schema
  `getFlightInfo` advertised (enums, JSON, DateTime), computed fields cannot be completed, and ADAS's coercions
  are skipped.
- *Rejected: page with repeated `LIMIT`/`OFFSET`.* Each page re-reads every earlier row. Without a total
  `ORDER BY`, pages overlap or skip rows, and data changing between pages makes the export inconsistent.

### `-1` selects streaming mode, server-wide; the default stays `10000` for now

There is no per-caller or per-statement opt-in. The maintainers accepted that, once an operator selects the mode, a
BI query with no `LIMIT` streams its whole result instead of failing fast. A client bounds its own result with a
`LIMIT`, which runs as written. The default stays `10000` in the release that adds the mode, and a later release is
planned to make `-1` the default. The 10 000-row cap existed to bound the heap a materialized result took, and
streaming removes that reason. Changing the default at once, though, would move every existing Flight client to a new
read path on upgrade, and would refuse some no-`LIMIT` heavy-column queries that work under the cap. The mode is called *streaming mode* in the specs and docs,
because "unbounded query" already means a statement with no `LIMIT`.

- *Rejected: a privilege that lifts the cap for an export caller.* It is safer on a shared instance, but it adds
  to the access model for a mode the operator turns on deliberately.

### Stated-only outer page: `StructuredQueryBuilder.UNBOUNDED_LIMIT`

The Flight producer passes `maxLimit = UNBOUNDED_LIMIT` (`-1`) in streaming mode. It reaches the two places that
otherwise invent a page:

- `applyPage` renders an outer `GOVERNED` block's page as stated, the way `NESTED` does.
- `ReadShaping.governedPage` returns no page when no `LIMIT` was stated, so no late plan is built and the
  statement returns every row. A stated `LIMIT` still produces a page, so an explicit-`LIMIT` statement is
  late-materialized exactly as today.

The sentinel rides the existing `maxLimit` plumbing, so composite and set-operation statements get it through
`CompositeQueryBuilder.render(root, GOVERNED, maxLimit)` with no new parameter. `effectiveQuery` and
`rejectIfTruncated` are skipped in streaming mode; `maxRows + 1` is never computed there.

- *Rejected: a third `LimitPolicy`.* The policy-taking `build` overload skips `shaped`, so routing through it
  would drop late materialization and pushdown for explicit-`LIMIT` statements. Threading a new policy into
  `shaped` is the same change as the sentinel, with more parameters.

### One Flight time ceiling: `flight.stream-timeout`

The new property is the `max_execution_time` of every Flight statement, capped and streaming, and of the rebuild
statements it triggers, each under what is left. In streaming mode it also bounds how long the producer waits
for a slow client. The default is `1h`, because an export of millions of rows needs minutes. It must be at least
one second, checked in `FlightProperties` with a message naming `flight.stream-timeout`. The memory ceiling and
spill threshold are unchanged.

- *Rejected: raise `QUERY_BUDGET_TIMEOUT`.* That would also lengthen every REST and DSL query.
- *Rejected: no ceiling in streaming mode.* A runaway or forgotten stream would then hold its slot and
  ClickHouse forever.

### Streaming settings

A streamed statement also carries `max_bytes_before_external_sort = query.budget.spill-threshold` and
`max_bytes_ratio_before_external_sort = 0`. These are measured as the only combination under which a sort larger
than the memory ceiling spills on 26.8. It also carries its own query id,
`adas-query-stream-{uuid}`, so it can be killed.

### Pacing by polling, not callbacks

The producer cannot rely on `onReady` or `onCancel`. Before each `putNext`, which runs inside
`ArrowBatchWriter.drain`'s sink because `drain` clears the root after each flush, it polls
`listener.isReady()` and `listener.isCancelled()` with short sleeps, until one of three things happens:

- the listener is ready: send the batch;
- it is cancelled: stop;
- the stream's deadline passes: fail with the budget error.

While it waits it reads nothing from ClickHouse, so ClickHouse blocks on its socket write.

- *Rejected: `CallbackBackpressureStrategy`.* Its callbacks never arrive while the producer is blocked, so a slow
  client would wait out its whole timeout and fail.

### Cancellation: `KILL QUERY` from the call context's cancel listener

Streaming registers `io.grpc.Context.current().addListener` for the call. On cancellation it sets a flag and,
on a separate thread, sends `KILL QUERY WHERE query_id = '<the stream's id>' ASYNC` on the stream's replica
client. That stops a statement still computing, which a dropped connection does not. After the first batch the
flag alone also stops the stream at the next send, and closing the reader drops the connection.

The kill needs `SELECT ON system.processes` for the read user. It is best-effort: without the grant it is refused
and logged once at WARN. A streamed statement that is sending rows still stops, because its connection is dropped. A
statement with no response to drop (a streamed one before its first rows, a capped-mode one, a rebuild) runs on, and
keeps the call's concurrency slot, until it answers or reaches its ceiling.
`docs/clickhouse-server.md` and the upgrade guide carry the grant.

- *Rejected: close the response from the cancel thread.* Before the first block there is no response:
  `Client.query` is synchronous and blocks until headers arrive, which is after a sort finishes.
- *Rejected: progress headers (`send_progress_in_http_headers`) to make ClickHouse notice a dropped connection.*
  They work, but ADAS cannot drop a connection it does not yet hold, and an hour of computing would send thousands
  of headers.

### A failure after the first batch is an error, never a completion

On any failure after `listener.start`, the producer calls `listener.error(...)` and never `completed()`. The
re-run on the primary is allowed only while no group has reached the sink, through a `queryWithin` overload that
takes a `mayRerun` check. A call already cancelled when its attempt is about to go out sends no statement: the
call's `QueryCancellation` refuses it.

### One cancellation for every statement of a call

The producer binds a `QueryCancellation` around the call, in either mode, and the gRPC context's listener cancels
it. `ClickHouseClientWrapper` registers each statement issued under it while the statement is in flight: the
streamed row statement, the statement of capped mode (given an `adas-query-read-{uuid}` id for the purpose) and each
request-body rebuild statement. A cancel drops an open response first, which is local, then kills the statement by
its id, and no further statement is started. Capped mode needs this as much as streaming mode, because it runs
under the same hour-long ceiling.

- *Rejected: pass a kill callback down each call path.* It reached the streamed statement only, so a capped
  statement and a rebuild in progress ran on after a cancel.

### The mid-response error block is taken out of the data

ClickHouse writes a mid-response error into the body, as
`\r\n__exception__\r\n<tag>\r\n<message>\n<size> <tag>\r\n__exception__\r\n`, with the tag announced in the
`X-ClickHouse-Exception-Tag` header. It then closes the connection without the closing chunk. client-v2 0.9.8
ignores the block, so its row reader decodes the text as rows. Measured: a string row `"\n__exception_"`, and
nonsense numbers. `ExceptionBlockGuard` sits between the body and the reader:
- It holds back as many bytes as the block's opening, so none of the block reaches the reader.
- At the block it raises the block's own error, as a `ServerException` with its ClickHouse code. A timeout or a memory
  ceiling then translates to the budget error, and a failure ClickHouse decided is not taken for an unreachable server.

The reader is built directly, as `newBinaryFormatReader` builds it, because this service sets no type hints.

Streamed statements turn ClickHouse's response compression off (`compress=0`). With it on, the block sits inside the
last LZ4 frame. client-v2's LZ4 stream, asked for more bytes than that frame holds, goes on to the next frame, meets
the broken body and throws, losing the decoded text. Depending on read boundaries, it would otherwise hand those bytes
on as rows. A plain chunked body is read chunk by chunk, so the guard always sees the whole block.

- *Rejected: detect the block without the tag.* Data could contain the marker. The random per-response tag cannot
  collide.
- *Rejected: keep compression and read the LZ4 stream a byte at a time.* That is too slow for an export, and the stream
  offers no `available()` to read up to a frame boundary.

When a read fails at or past the statement's deadline with no error block, for example because the connection
dropped, the producer reports the Flight time ceiling's budget error.

### A stream given up early drops its connection

client-v2's `QueryResponse.close()` closes httpclient5's response gracefully, and that reads and discards the rest
of the body before discarding the connection anyway. A stream given up early would therefore read the result to its
end, and ClickHouse would compute it for nobody. `StreamedResponses.abort` calls `close(CloseMode.IMMEDIATE)`, which
shuts the connection at once, so ClickHouse stops at its next write. A blocked read on another thread is unblocked
safely too. The reading thread aborts on every early exit, and the kill thread aborts after its `KILL QUERY`. Only a
read that reached the end of the result closes gracefully.

client-v2 0.9.8 exposes neither the HTTP response nor the tag header, so `StreamedResponses` reads the private
`QueryResponse.httpResponse` field reflectively. This is a known shortcut, marked in code. An integration test fails if
the field moves, because the abort would then drain and the guard would be off.

### Computed fields completed per group

`ComputedFieldCompleter` is called once per group of `flight.batch-rows` rows read, so `MAX_ROUNDS` and
`MAX_ANCESTORS` apply per group, and its one WARN line for `partial` rows is per group too. Rebuild statements run
between groups, on the stream's replica, while the row statement stays open, so a stream with computed fields
holds at most two ClickHouse queries. A rebuild longer than ClickHouse's HTTP send timeout drops the row
statement. The stream then ends with an error.

- *Rejected: refuse computed fields in streaming mode.* With `-1` server-wide, that would break a Flight client
  selecting `request_body_full` with `LIMIT 10`, which works today.

### Bodies are read in the row statement

A statement with no `LIMIT` is not late-materialized, so it joins the payload over its window. Under a cap such a
statement was clamped to a page and late-materialized, so a statement that returned a few rows there can be
refused in streaming mode; stating any `LIMIT` restores the page. A large window
hits `query.budget.max-memory` with the existing `query_budget_exceeded` error (`INVALID_ARGUMENT` over Flight).
The maintainers chose this over a per-batch body fetch, for the least code until body exports show they need
more.

## Risks / Trade-offs

- **A stalled client or a slow rebuild drops the stream.** ClickHouse drops the row statement after its HTTP send
  timeout (30 s by default). → The stream ends with an error, never a completion. ADAS ends a stream whose client
  read nothing for 20 s, just below that timeout, so a result left unread cannot hold a concurrency slot for the whole ceiling.
- **Cancel before the first row needs a grant.** Without `SELECT ON system.processes`, a cancelled statement
  that is still computing runs until it answers or reaches its ceiling, and keeps its concurrency slot until then. →
  Document the grant as needed wherever Flight is enabled, and log the refusal once.
- **The kill can race the request.** A `KILL QUERY` sent before the statement registered finds nothing. → The
  kill is repeated a few times while the statement is running and it matched nothing.
- **A streamed result goes over the wire uncompressed.** Compression has to be off for the guard to see the error
  block. → A cost in bandwidth between ADAS and ClickHouse, usually on one network. Statements that are not
  streamed keep compression.
- **The reflective access to client-v2's response is pinned to 0.9.8.** → `ClickHouseStreamIntegrationTest` covers
  both uses, so an upgrade that moves the field fails the build.
- **A connection that drops mid-stream without an error block is still an anonymous read failure.** → It maps as
  ClickHouse being unavailable, however long the stream has run: a ceiling reached mid-stream arrives with its
  code through the error block. It is still an error, never a completion.
- **A body export with no `LIMIT` over a large window is refused.** → Accepted for now and documented.
- **Long streams share the connection pool and the concurrency slots.**
  - The pool has 10 connections per client, and four long streams hold four of them, more briefly with rebuilds.
    → Left as is. The ceiling and `FLIGHT_MAX_CONCURRENT_STREAMS` bound it.
  - A stream holds a slot for its whole length, and with the 1h ceiling a heavy capped BI query can too.
    → Operators tune `FLIGHT_STREAM_TIMEOUT` and `FLIGHT_MAX_CONCURRENT_STREAMS`.

## Migration Plan

- No data migration. `FLIGHT_MAX_ROWS` keeps its default of `10000`, so a deployment moves to streaming mode only
  when its operator sets `-1`.
- `FLIGHT_STREAM_TIMEOUT` takes effect on upgrade for every Flight query: `1h` instead of the query budget's ceiling.
  An operator who wants the old behaviour sets it to the old `QUERY_BUDGET_TIMEOUT` value.
- Grant `SELECT ON system.processes` to the read user so that a cancel stops a statement that is still
  computing.
- The release's upgrade guide, `docs/release-0.25-upgrade.md`, says all three.
- Rollback: leave `FLIGHT_MAX_ROWS` unset and set `FLIGHT_STREAM_TIMEOUT` to the old `QUERY_BUDGET_TIMEOUT` value, or
  redeploy the previous version after removing `FLIGHT_MAX_ROWS=-1`, which that version does not accept. Nothing is
  stored.
