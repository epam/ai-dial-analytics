## 1. Measure on a local ClickHouse 26.8

- [x] 1.1 Find out whether a large `ORDER BY` spills under a 2 GB `max_memory_usage`. It does not by default. It
      spills only with `max_bytes_before_external_sort` and `max_bytes_ratio_before_external_sort = 0`
      (recorded in design.md).
- [x] 1.2 Measure what happens to an HTTP `SELECT` whose reader stops reading. It is dropped after
      `http_send_timeout`, 30 s, with code 209. A URL-level override did not take effect.
- [x] 1.3 Find out what stops a query that is still computing when its client drops. A dropped connection does
      not, with or without `cancel_http_readonly_queries_on_client_close`. `KILL QUERY` by id works for the
      query's own user once it holds `SELECT ON system.processes`.
- [x] 1.4 Capture the wire form of a mid-response failure: an `__exception__` block, then the connection closes
      without the closing chunk.
- [x] 1.5 Read client-v2's defaults: `max_open_connections` 10 and `socket_timeout` 0. Left unchanged.
- [x] 1.6 Pin, in an integration test through `ClickHouseClientWrapper.stream`, that a failure ClickHouse raises
      after rows were sent ends the read with an error, over a `UInt64` and over a `String` column, never as a
      clean end.

## 2. Configuration

- [x] 2.1 `FlightProperties`: `maxRows` must be `-1` (streaming) or at least `1`, with a message naming
      `flight.max-rows`, plus a `streaming()` accessor.
- [x] 2.2 `FlightProperties.streamTimeout`: at least one second, with a message naming `flight.stream-timeout`.
- [x] 2.3 `application.yml`: `stream-timeout: ${FLIGHT_STREAM_TIMEOUT:1h}`.
- [x] 2.4 `docs/configuration.md`:
      - Change the `FLIGHT_MAX_ROWS` row to cover `-1`.
      - Add a `FLIGHT_STREAM_TIMEOUT` row.
      - Add "not Flight" to the `QUERY_BUDGET_TIMEOUT` row.
      - Add "also a streamed sort" to the `QUERY_BUDGET_SPILL_THRESHOLD` row.

## 3. Flight time ceiling (both modes)

- [x] 3.1 `QueryBudget.flight(budget, timeout)` combines the query budget's memory ceilings with
      `flight.stream-timeout`. `StructuredQueryService`'s Flight `execute` overloads take the timeout, and
      `QueryBudget.translate` names `flight.stream-timeout` for a Flight refusal.
- [x] 3.2 Pass `flight.stream-timeout` from the producer's capped path.
- [x] 3.3 Unit test: a Flight statement's settings carry `max_execution_time` from `flight.stream-timeout`, a REST
      statement's from `query.budget.timeout`, and the Flight refusal names `flight.stream-timeout`.

## 4. Stated-only outer page (streaming mode)

- [x] 4.1 Add `StructuredQueryBuilder.UNBOUNDED_LIMIT`. Under it, `applyPage` renders a governed page as stated,
      and `ReadShaping.governedPage` returns no page when no `LIMIT` was stated, so no late plan is built.
- [x] 4.2 Unit tests:
      - Under `UNBOUNDED_LIMIT`, a single-block and a composite statement with no `LIMIT` render no `LIMIT`.
      - A statement projecting a heavy late enrichment with no `LIMIT` renders no page block.
      - An explicit `LIMIT 5 OFFSET 2` renders as written and stays late-materialized.
      - The default overload still renders 100.

## 5. Streaming read

- [x] 5.1 `ClickHouseClientWrapper.stream`:
      - Use `client.query` with `wait_end_of_query` left at `0`, and `newBinaryFormatReader`.
      - Read values by index with `readValue`, so NULL cells are kept.
      - Have the caller set the query id, and hand the caller a kill action before the request is sent. The
        action runs `KILL QUERY … ASYNC` on the bound client and closes the response.
      - The span covers the whole read.
      - Translate failures as `execute` does, and let callback failures through untouched.
- [x] 5.2 `ReplicaRouter.queryWithin(body, mayRerun)` re-runs on the primary only while `mayRerun` holds.
- [x] 5.3 `StructuredQueryExecutor.stream` / `streamComposite`:
      - Mint `adas-query-stream-{uuid}`.
      - Build rows as `materialize` does, and group them by `flight.batch-rows`.
      - Complete computed fields per group, under fresh bounds and what is left of the ceiling.
      - Allow the re-run on the primary only before the first group.
- [x] 5.4 `QueryBudget.streamSettings` adds `max_bytes_before_external_sort` (the spill threshold) and
      `max_bytes_ratio_before_external_sort = 0`, and nothing else.
- [x] 5.5 Unit tests:
      - `ReplicaRouter` re-runs before the first group but not after.
      - The executor groups rows at `batchRows`, calls the completer once per group, and seeds NULL cells.

## 6. Producer (streaming mode)

- [x] 6.1 `AdasFlightSqlProducer.streamQuery`, streaming path:
      - Plan the statement and take the gate.
      - Register a gRPC `Context` cancel listener that kills the statement on a separate thread.
      - `listener.start(root)`.
      - For each group: `ArrowBatchWriter.drain`, whose sink polls `isReady`/`isCancelled` until ready, cancelled
        or the deadline, then calls `putNext`.
- [x] 6.2 Outcomes:
      - Cancelled: stop and send nothing more.
      - Deadline passed while waiting: fail with the budget error naming `flight.stream-timeout`.
      - A read that fails at or past the deadline: report the same error.
      - Any failure after `start`: `listener.error(...)`, never `completed()`.
      - Release the gate and close the child allocator on every path.
- [x] 6.3 Log the rows sent and the outcome at debug, with messages on `SqlLog` only. Log a refused kill once at
      WARN.
- [x] 6.4 Update the `getStreamSqlInfo` comment that says nothing cancels a running query.
- [x] 6.5 Unit tests for the wait loop:
      - It never calls `putNext` while not ready.
      - It stops on cancel.
      - It fails once the deadline passes.

## 7. Integration tests (Testcontainers ClickHouse)

The suite runs in CI. Locally, run only the tests this change adds.

- [x] 7.1 `ClickHouseClientWrapper.stream`:
      - It streams NULL cells.
      - A mid-response `throwIf` over a `UInt64` and over a `String` column raises (task 1.6).
      - The kill action stops a computing statement for a user holding `SELECT ON system.processes`.
- [x] 7.2 Flight with `flight.max-rows=-1` and `flight.batch-rows=2`:
      - 7 rows arrive in four batches.
      - `LIMIT 1000001 OFFSET 2` streams 5 rows and `LIMIT 3` streams 3.
      - A join and a `UNION ALL` stream unbounded.
      - A no-`LIMIT` projection of `"dial_usage_log_payload.request_body"` over more than 100 rows returns every row.
      - A catalog statement still works.
      - REST still returns 100.
- [x] 7.3 A streamed `request_body_full` over several groups returns `rebuilt` on every row.
- [x] 7.4 Startup: `flight.max-rows=0` and `flight.stream-timeout=500ms` each fail, naming the property.
- [x] 7.5 Keep every `FlightRowCapIntegrationTest` capped-mode assertion passing unchanged.

## 8. Specs and docs

- [x] 8.1 Main `openspec/specs/flight-sql-endpoint/spec.md`, edited directly:
      - Its Purpose paragraph names streaming mode and `flight.stream-timeout`.
      - Its "Implementation notes" cover the streaming path.
- [x] 8.2 `docs/sql-reference.md`: the transport table row, the composite and set-operation clamp notes, and the
      errors table (the Flight time ceiling; a stream that ended without completion).
- [x] 8.3 `docs/heavy-columns.md`: on a streamed Flight result, the rebuild runs per group.
- [x] 8.4 `docs/clickhouse-server.md`: `GRANT SELECT ON system.processes TO <reader>`, needed wherever Flight is
      enabled, and what happens without it.
- [x] 8.5 `docs/release-0.25-upgrade.md`:
      - `FLIGHT_STREAM_TIMEOUT` now governs capped Flight queries.
      - `FLIGHT_MAX_ROWS=-1` opts into streaming.
      - The grant needed wherever Flight is enabled.
- [x] 8.6 Check that every contract a test pins has a scenario, and that the docs agree. Run
      `openspec validate add-flight-unbounded-streaming --strict` and `.claude/skills/pr-ready/hygiene-sweep.pl`.

## 9. Review fixes

- [x] 9.1 Drop the connection on every early exit, and from the kill thread, with `close(CloseMode.IMMEDIATE)`
      (`StreamedResponses`). The graceful close drains the body. Pinned by
      `ClickHouseStreamIntegrationTest.earlyExitDropsTheConnectionInsteadOfReadingTheRest`.
- [x] 9.2 Take ClickHouse's mid-response error block out of the data and raise it with its code
      (`ExceptionBlockGuard`), and stream with `compress=0` so the block is never lost inside an LZ4 frame. Pinned by
      `ExceptionBlockGuardTest` and the mid-response cases in `ClickHouseStreamIntegrationTest`: genuine rows only, a
      query error rather than unavailable, and `TIMEOUT_EXCEEDED` kept.
- [x] 9.3 Send no statement for a call already cancelled (the producer's `killer` refuses). Log a refused kill at
      WARN only when it is `ACCESS_DENIED`.
- [x] 9.4 Tests the review found missing:
      - producer outcomes: complete, fail after the first batch, cancel after it, cancel before sending
        (`AdasFlightSqlProducerStreamingTest`);
      - per-group rebuild bounds under `max-ancestors=2`;
      - a join and a `UNION ALL` over more than 100 rows;
      - executor grouping and NULL seeding (`StructuredQueryExecutorTest`).

- [x] 9.5 Stop every statement of a cancelled call, in either mode, through one `QueryCancellation`: the streamed
      statement, the statement of capped mode and a rebuild in progress. Drop the response before the kill, repeat a
      kill that matched nothing, and start no statement after a cancel. Pinned by `ClickHouseStreamIntegrationTest`
      and `AdasFlightSqlProducerStreamingTest`.
- [x] 9.6 End a stream whose client reads nothing for 20 s (`awaitReady`) with `DEADLINE_EXCEEDED`, so it cannot
      hold a permit for the whole ceiling. The wait sits below ClickHouse's 30 s send timeout.
- [x] 9.7 Report a connection broken partway through a response as unavailable (`ClickHouseFailures`), and drop the
      rewrite of any late failure into the timeout: a ceiling reached mid-stream keeps its code.
- [x] 9.8 Give a rebuild after a re-run on the primary the ceiling less what was spent, once.
- [x] 9.9 Raise the ClickHouse floor to 26.3 LTS, where the exception-tag header is always sent, and refuse a
      streamed response that lacks it. Document that a statement with no `LIMIT` over a heavy column has no page.
- [x] 9.10 Refuse a row ceiling and a stream timeout too large to compute with at startup.
- [x] 9.11 Keep `flight.max-rows` at its default of `10000`, so streaming mode is opt-in in the release that adds it.
- [x] 9.12 Take single-byte reads of a streamed body on a fast path, keep a multi-line ClickHouse error whole, and
      give each streamed attempt settings of its own.

## 10. Verify

- [ ] 10.1 `./gradlew clean build` passes.
