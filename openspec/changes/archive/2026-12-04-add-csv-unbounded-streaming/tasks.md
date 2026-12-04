## 1. Decide and measure

- [x] 1.1 Find how to end a committed response without completing it and with nothing appended. Tomcat closes a
      committed response without its final chunk when an exception reaches the container, but its error page may then
      be written into the body. Record the mechanism in design.md; task 8.4 pins it over a real socket.
- [x] 1.2 Measure the server's blocking write timeout for a client that stops reading (Tomcat's connector default),
      on a local setup. State the bound in the query-csv-export delta ("A client that stops reading loses its
      export"). If it is longer than is acceptable for holding a slot, set it, and record why in design.md.
- [x] 1.3 Decide whether the fixed group size equals Flight's default (`1024`). It is an internal constant, not a
      property.
- [x] 1.4 Decide whether to rename or generalize `QueryBudget.flight` now that it has two callers, together with the
      property its refusal message names, so a CSV refusal names `query.csv.stream-timeout` and a Flight refusal
      still names `flight.stream-timeout`.
- [x] 1.5 Decide the shape in which `StructuredQueryService.stream` hands out the output column names before the
      first group.
- [x] 1.6 Find how an SQL `OFFSET` with no `LIMIT`, and a DSL offset page with an offset and no limit, render under
      `UNBOUNDED_LIMIT` on Flight, and make CSV agree. If the delta's wording ("as they do on a streamed Flight
      result") can name the outcome, write it there.
- [x] 1.7 Name the 429 `ErrorView` code, and write it into the query-csv-export delta's 429 scenarios.
- [x] 1.8 Decide where the pool size is computed, given that `ClickHouseClients.builder` is static and sees only
      `ClickHouseProperties`.
- [x] 1.9 Decide whether `query.csv.stream-timeout` also refuses a value too large to compute with, as
      `flight.stream-timeout` does above 36500 days. If so, add it to the delta and its startup scenario.

## 2. Configuration

- [x] 2.1 A `query.csv` properties record: `streaming` (default `false`), `streamTimeout` (default `1h`, at least one
      second), `maxConcurrentStreams` (default `4`, at least `1`), each refusal naming its property, checked whether
      or not streaming is on.
- [x] 2.2 `application.yml`: bare `streaming: ${QUERY_CSV_STREAMING:false}`,
      `stream-timeout: ${QUERY_CSV_STREAM_TIMEOUT:1h}` and `max-concurrent-streams: ${QUERY_CSV_MAX_CONCURRENT_STREAMS:4}`
      lines under `query.csv`.
- [x] 2.3 `docs/configuration.md`: a "CSV export streaming" table under "Query surface" with one row per variable;
      add "or a streamed CSV export" where the `QUERY_BUDGET_TIMEOUT` row names Flight's own ceiling and where the
      `QUERY_BUDGET_SPILL_THRESHOLD` row names a streamed Flight sort.

## 3. Streaming read

- [x] 3.1 `StructuredQueryService.stream` (single-entity and composite) hands the output column names to the caller
      before the first group, in the shape chosen in 1.5, also when the result is empty. Flight ignores them.
- [x] 3.2 The time ceiling of a streamed CSV export is `query.csv.stream-timeout`, and its refusal names that property
      (per 1.4). Flight's refusals keep naming `flight.stream-timeout`.

## 4. Gate and errors

- [x] 4.1 A CSV stream gate: a fail-fast semaphore of `query.csv.max-concurrent-streams`, separate from
      `FlightStreamGate`, released in `finally` on every exit.
- [x] 4.2 A refused slot raises an exception that `DefaultExceptionHandler` maps to HTTP 429 with the code chosen in
      1.7.
- [x] 4.3 `DefaultExceptionHandler` writes nothing into a committed CSV response: a failure after the first byte ends
      the connection incomplete by the mechanism found in 1.1, and is logged with the rows sent, its message on
      `SqlLog` only.

## 5. Streaming endpoints

- [x] 5.1 `CsvResultWriter`: an incremental form (header record, then records per group) that renders every cell
      exactly as `write` does. `write` stays for capped mode.
- [x] 5.2 `QueryCsvController`, streaming mode, `execute-csv`: take a slot, call `stream` with
      `query.csv.stream-timeout` and the group size from 1.3, write nothing before the first group or the end of the
      statement, then status 200, today's `Content-Type` and `Content-Disposition`, no `Content-Length`, the header
      record and each group's records. `include_total` is ignored.
- [x] 5.3 `execute-sql-csv`, streaming mode: plan the statement first (before the slot), answer an
      `INFORMATION_SCHEMA` statement as today without a slot, and stream a single-block or composite translation as
      5.2 does.
- [x] 5.4 A write that fails because the client went away stops the export, kills its statements through
      `QueryCancellation` (bound around the request, as the Flight producer does), frees the slot and reports nothing.
- [x] 5.5 Capped mode keeps today's path unchanged: `execute`/`run`, `ResponseEntity<byte[]>`, `X-Total-Count`.
- [x] 5.6 OpenAPI annotations on both operations: the descriptions state the limits per mode, `X-Total-Count` is
      capped mode only, and a `429` response is declared.

## 6. Connection pool

- [x] 6.1 Size the ClickHouse client pool `10 + 2 × (flight.max-concurrent-streams + query.csv.max-concurrent-streams)`,
      counting each limit only when its surface is enabled (`flight.enabled`, `query.csv.streaming`), where 1.8
      decided. No new property.
- [x] 6.2 Unit test: the pool size for each combination of the two surfaces on and off.

## 7. Unit tests

- [x] 7.1 The incremental writer produces the same bytes as `write` for the same rows, an empty result included.
- [x] 7.2 Startup rejects `query.csv.stream-timeout=500ms` and `query.csv.max-concurrent-streams=0`, naming each
      property.
- [x] 7.3 The gate refuses the request past its limit and frees the slot on every exit path: success, failure before
      the first group, failure after it, client gone.
- [x] 7.4 A CSV refusal at the time ceiling names `query.csv.stream-timeout`; a Flight refusal still names
      `flight.stream-timeout`.

## 8. Integration tests (Testcontainers ClickHouse, a context with `query.csv.streaming=true`)

The suite runs in CI. Locally, run only the classes this change adds, one class per run.

- [x] 8.1 A result many groups long arrives complete and in order on both endpoints, with no `Content-Length`; an
      empty DSL result is the header record alone.
- [x] 8.2 A stated limit above 1000 is honoured on both endpoints, while `execute-sql` still refuses it; a request
      with no limit returns every row; `include_total` yields no `X-Total-Count`.
- [x] 8.3 A join and a `UNION ALL` stream unbounded; a computed field is complete on every row of every group; an
      `INFORMATION_SCHEMA` statement still works and takes no slot.
- [x] 8.4 Over a real socket (`@SpringBootTest(webEnvironment = RANDOM_PORT)` and a real HTTP client, not MockMvc):
      a failure after the first row (a tiny `query.csv.stream-timeout` over a slow query) makes the client's read of
      the body fail, and the bytes received hold no `ErrorView` text.
- [x] 8.5 Over a real socket: a client that closes mid-download leaves no matching query in `system.processes`, and
      the slot is free again.
- [x] 8.6 A failure before the first row is an `ErrorView` with its status: an unknown field (400), a ceiling reached
      before any row (422 naming `query.csv.stream-timeout`). With every slot taken, a valid request and one naming
      an unknown field are both 429.
- [x] 8.7 With streaming off, every existing CSV test passes unchanged.

## 9. Specs and docs

- [x] 9.1 Bring the delta specs in line with 1.1–1.9 (the write-timeout bound, the 429 code, the `OFFSET` rendering,
      any upper bound on the timeout), and check that every contract a test in groups 7 and 8 pins has a scenario.
- [x] 9.2 `docs/sql-reference.md`: the `execute-sql-csv` row of the transport table and the "CSV results" section
      state both modes; the errors table gains the 429 and the incomplete transfer.
- [x] 9.3 `docs/clickhouse-server.md`: the `SELECT ON system.processes` grant is also needed where CSV streaming is
      on, and what happens without it.
- [x] 9.4 `docs/heavy-columns.md`: the no-limit body export note covers a streamed CSV export, and the rebuild runs
      per group there too.
- [x] 9.5 `docs/release-0.25-upgrade.md`: a "what else is new" entry for CSV streaming, and the grant step's
      condition widened to "Flight SQL enabled or CSV streaming on".
- [x] 9.6 `docs/kubernetes-exposure.md`, "Request and response sizes": with CSV streaming on, a CSV export is not
      built in full and carries no `Content-Length`; a proxy in front of the HTTP port must allow a response that
      starts late and runs long, and must not buffer it whole. Note what a client that buffers the whole response
      costs, and that a relay must pass a broken connection on.
- [x] 9.7 Regenerate `docs/openapi.json` with `./gradlew updateOpenApi` (it runs
      `OpenApiDocumentSnapshotIntegrationTest` with `openapi.update=true` and rewrites the file from the served
      document; the same test in `test` fails while the file is stale).
- [x] 9.8 Run `openspec validate add-csv-unbounded-streaming --strict`.

## 10. Follow-ups

- [x] 10.1 The shared streaming read ends a group at its row bound or once its rows are estimated at
      `query.stream.group-max-bytes` (8 MiB by default), whichever comes first, a single row
      above the cap a group of its own; for a statement projecting a rebuilt body, each row counts as no less than the
      average completed row last measured and a group holds up to `query.stream.rebuilt-group-start-rows` rows (16 by
      default) until then. Unit tests in
      `StructuredQueryExecutorTest`; the delta specs of all four capabilities, and the Flight requirements "Flight
      streams the completed value of a computed field" and "A streamed result is paced by its client and ends with
      it" as MODIFIED; `docs/clickhouse-server.md`, `docs/heavy-columns.md`, `docs/release-0.25-upgrade.md`,
      `docs/sql-reference.md`.
- [x] 10.2 A budget refusal names the property that sets the ceiling it exceeded: a stream's timeout property for its
      wall-clock ceiling, `query.budget.*` for memory and on the REST and DSL surfaces. `ClickHouseBudget.translate`
      hands the ceiling on; the pipeline budgets' messages are unchanged. `QueryBudgetTest`.
- [x] 10.3 `query.csv.stream.incomplete`, tagged `reason` `client` or `failure`, counts each export that ends
      incomplete after its first byte. `CsvStreamerTest` covers both reasons, a clean export and a failure before the
      first byte.
- [x] 10.4 `CsvStreamingIntegrationTest`: no upper bound on the release time of a client that stops reading, and 60 s
      waits for a client that closes or stalls.
- [x] 10.5 The average is taken over a group's rows that have a body, and a group with none measures nothing;
      `estimate` counts an array inside a tuple; the texts claim no bound on a group's bytes; a streamed CSV memory
      refusal names `query.budget.*` alone (sentence and scenario in query-csv-export). `StructuredQueryExecutorTest`
      covers delta rows after rows stored whole, a group after small completed rows and a group of rows with no body.
- [x] 10.6 The group byte cap and the start-rows limit are properties, `query.stream.group-max-bytes`
      (`QUERY_STREAM_GROUP_MAX_BYTES`, default `8388608`) and `query.stream.rebuilt-group-start-rows`
      (`QUERY_STREAM_REBUILT_GROUP_START_ROWS`, default `16`), each at least `1`, shared by both streaming surfaces:
      `QueryStreamProperties`, injected into `StructuredQueryExecutor`; rows in `docs/configuration.md`.
      `QueryStreamPropertiesTest` covers the defaults and the refused values; `StructuredQueryExecutorTest` covers
      configured values and an earlier average kept across a group of rows with no body.

## 11. Verify

- [x] 11.1 Run `.claude/skills/pr-ready/hygiene-sweep.pl` on the branch and judge every hit.
- [ ] 11.2 `./gradlew clean build` passes.
