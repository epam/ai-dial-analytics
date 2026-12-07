## Why

Exporting a part of the dataset as a CSV file over plain HTTP stops at 1000 rows today (100 when the request states
no limit), runs under the 20 s query budget, and builds the whole response in memory. A client that needs more must
speak Flight SQL. The Flight transport already streams a result of any size from ClickHouse to its client
(`FLIGHT_MAX_ROWS=-1`), and that streaming read is not tied to Arrow. The CSV endpoints should be able to use it, so
an export of any size flows to the HTTP client as ClickHouse produces it and neither side holds all of it.

## What Changes

- New `query.csv.streaming` (`QUERY_CSV_STREAMING`, default `false`) selects **streaming mode** for both CSV
  endpoints, `POST /v1/queries/execute-csv` and `POST /v1/queries/execute-sql-csv`, for every client alike. No
  per-request opt-in. Capped mode, the default, is unchanged in every respect, its 20 s budget included.
- In streaming mode:
  - No default limit and no maximum limit. A request with no limit returns the whole result, and a stated
    `LIMIT`/`OFFSET` (SQL) or offset page (DSL) runs as written, above 1000 included. Every other rejection is
    unchanged. The same body can now return more rows on the CSV endpoint than on its JSON twin.
  - `include_total` is ignored: no count is taken and no `X-Total-Count` is sent. It is not an error.
  - Rows are read as ClickHouse produces them and written to the client one group at a time, so memory per export is
    bounded by a group. A slow client slows the read from ClickHouse; nothing is queued for it.
  - Nothing is written until the first group arrives, so every failure before then is still an `ErrorView` with its
    usual status. **BREAKING (streaming mode only):** a failure after the first byte ends the connection without
    completing the response, so the client's read fails; no error text is appended. A client must treat a transfer
    that did not complete as an incomplete export.
  - A client that disconnects mid-download stops its ClickHouse statements, killed by query id; a statement computing
    its next rows at that moment needs the read user's `SELECT ON system.processes` grant for that, as on Flight.
  - Computed fields (`request_body_full`, `request_body_rebuild`) are completed per group, with the rebuild bounds
    applying per group, as on a streamed Flight result.
- New `query.csv.stream-timeout` (`QUERY_CSV_STREAM_TIMEOUT`, default `1h`, at least `1s`): the wall-clock ceiling of
  a streamed export. A budget refusal names it.
- New `query.csv.max-concurrent-streams` (`QUERY_CSV_MAX_CONCURRENT_STREAMS`, default `4`, at least `1`): streamed
  exports running at once. A request past it is refused with **HTTP 429** and a new `ErrorView` code. With every slot
  taken, a request that would be a 400 for a reason the query builder finds gets the 429 instead, as on Flight; a
  malformed body, a failed bean validation and an SQL statement that fails planning are still 400.
- The ClickHouse connection pool grows by two connections per stream the configuration admits, Flight's and CSV's,
  so other reads keep the 10 they have today. No new property.
- The JSON endpoints, `execute` and `execute-sql`, do not change.
- On both streaming surfaces, Flight's and CSV's, a group of rows read from ClickHouse also ends once its rows are
  estimated at `query.stream.group-max-bytes` (8 MiB by default), so groups are kept to about that size where it can
  be estimated; a client still has to take each group within ClickHouse's send timeout. The estimate is not the bytes
  sent, and a group can be larger: a single row above it, or rows that rebuild to more than estimated. A statement
  projecting a rebuilt body counts each row as no less than the average completed row last measured, with groups of
  up to `query.stream.rebuilt-group-start-rows` rows (16 by default) until then. Heavy rebuilt bodies therefore run
  more rebuild statements than before.
- New `query.stream.group-max-bytes` (`QUERY_STREAM_GROUP_MAX_BYTES`, default `8388608`, at least `1`) and
  `query.stream.rebuilt-group-start-rows` (`QUERY_STREAM_REBUILT_GROUP_START_ROWS`, default `16`, at least `1`): the
  two group sizes above, shared by Flight SQL streaming and streamed CSV exports.
- A budget refusal names the property that sets the ceiling it exceeded: a stream's timeout property for its time
  ceiling, `query.budget.*` for memory.
- A streamed CSV export that ends incomplete after its first byte is counted on `query.csv.stream.incomplete`.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `query-csv-export`:
  - "CSV execution endpoints mirror the JSON execution endpoints": the limits, the budget and "no more rows than the
    JSON endpoint" hold in capped mode; streaming mode is stated beside them.
  - "Total count travels in a response header": absent in streaming mode.
  - "CSV endpoint errors keep the ErrorView contract": holds until the first byte.
  - "CSV cells of a computed field carry its completed value": per group in streaming mode.
  - New: "CSV streaming mode is configured server-wide" and "A streamed CSV export is paced by its client and ends
    with it" (groups capped by rows and estimated size, the incomplete-export counter).
- `flight-sql-endpoint`:
  - "Execution reuses structured-query governance": the CSV surfaces keep the query budget's ceiling in capped mode
    only, and have a streaming mode of their own; a refusal names the property of the ceiling it exceeded.
  - "Flight streams the completed value of a computed field" and "A streamed result is paced by its client and ends
    with it": a group ends at `flight.batch-rows` rows or once its rows are estimated at
    `query.stream.group-max-bytes`.
- `structured-query`:
  - "Computed fields are projection-only and completed after the statement runs": a streamed CSV export completes
    per group too, and a streamed group is capped by estimated size.
  - "Caller values in a query resolve per execution": the CSV twin returns exactly the JSON rows in capped mode only.
- `data-sync`:
  - "Supported ClickHouse server version": a streamed CSV export is refused without the exception tag too.
  - "A rebuilt request body is readable beside the stored one": each group of a streamed CSV export is one read, and
    a stream of rebuilt bodies sizes its groups by the average completed row last measured.

## Impact

- **Code:**
  - `web/controller/query`: `QueryCsvController` (the streaming path on the request thread, the gate, the response
    that ends incomplete), `CsvResultWriter` (an incremental form), a new concurrency gate and properties class, and
    a filter that ends a failed export's response incomplete.
  - `service/query`: `StructuredQueryService.stream` hands out the output column names before the first group, and
    the time ceiling it builds can name `query.csv.stream-timeout` (today `QueryBudget.flight` names Flight's);
    `StructuredQueryExecutor` caps a streamed group by estimated size, sized by a new `configuration/QueryStreamProperties`;
    a refusal names only the property of the
    ceiling it exceeded (`QueryBudget`, `clickhouse/ClickHouseBudget`).
  - `web/handler`: `DefaultExceptionHandler` (the 429, and no write into a committed CSV response).
  - `clickhouse`: the client's connection pool size.
- **API:** `docs/openapi.json` (the endpoint descriptions state the limits, and the 429 response).
- **Configuration:** three new `query.csv.*` properties and two new `query.stream.*` properties, rows in
  `docs/configuration.md`.
- **ClickHouse:** the `SELECT ON system.processes` grant is also needed where CSV streaming is on.
- **Operations:**
  - A streamed export holds one Tomcat worker thread and one slot for its whole length, and up to two ClickHouse
    connections.
  - A proxy in front of the HTTP port must let a response start late and run long, and must not buffer it whole.
  - A client that buffers the whole response before saving it holds the whole export; with streaming on it should
    pipe the response through, or keep stating a limit.
- **Dependencies:** none new.
