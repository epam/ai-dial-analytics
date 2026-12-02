## Why

Exporting a part of the dataset needs more rows than any query surface returns. REST and CSV stop at 1000 rows,
and Flight stops at `flight.max-rows` (default 10000). Flight also reads the whole result into the JVM heap before
sending the first Arrow batch, and ClickHouse holds the whole result too, since ADAS asks it to wait for the end of
the query. Raising the cap only trades memory for reach. ADAS should pass on ClickHouse's own stream instead, so an
export of any size flows to the client in small batches and neither side holds all of it.

## What Changes

- **BREAKING:** `flight.max-rows` accepts `-1`, which selects **streaming mode** for every Flight client, and `-1` is
  the new default (it was `10000`). A client bounds its own result with a `LIMIT`; an operator keeps the old cap with
  `FLIGHT_MAX_ROWS=10000`. In streaming mode:
  - No implicit cap and no truncation probe.
  - An explicit `LIMIT`/`OFFSET` runs as written, whatever its size.
  - `0`, and any value below `-1`, fails startup with a message naming the property.
- In streaming mode, ClickHouse sends rows as the query produces them. ADAS reads them as they arrive and sends
  them as Arrow batches of `flight.batch-rows`, so memory per stream is bounded by the batch, not by the result.
  - A sort spills to disk at the query budget's spill threshold, as an aggregation already does.
  - Each streamed statement carries a query id of its own, `adas-query-stream-{uuid}`.
- The server waits for the client before each batch, so a slow client slows the ClickHouse read instead of growing
  server memory. ClickHouse's own HTTP send timeout still drops a reader that stalls past it, which ends the stream
  with an error.
- A client that cancels or disconnects stops its stream. ADAS also kills the statement's ClickHouse query by its
  id, which stops a query that is still computing. That requires the read user to hold
  `SELECT ON system.processes`; without the grant the kill is logged as refused.
- **BREAKING (streaming mode only):** a failure after the first batch ends the stream with an error status after
  the batches already sent, never with a clean completion. The capped-mode rule that a partial page is never
  streamed does not apply in streaming mode. The re-run on the primary replica happens only before the first batch.
- In streaming mode, the computed fields `request_body_full` and `request_body_rebuild` are completed per group of
  `flight.batch-rows` rows, with the rebuild bounds applying per group.
- Bodies are read in the streamed statement as today. A statement with no `LIMIT` that projects bodies over a window
  too large for the memory budget is refused with the budget error. No new optimization of the payload join is part
  of this change.
- New `flight.stream-timeout` (`FLIGHT_STREAM_TIMEOUT`, default `1h`):
  - It is the wall-clock ceiling of every Flight statement, in both modes. On Flight it replaces
    `query.budget.timeout`.
  - In streaming mode it also bounds how long the server waits for a slow client.
  - REST, DSL and CSV keep `query.budget.timeout`.
  - **BREAKING (capped Flight):** a query that was refused at the query budget's ceiling now runs up to
    `flight.stream-timeout`.
- Capped mode (`flight.max-rows >= 1`) is otherwise unchanged: the clamp, the probe row, "no partial page", late
  materialization and per-statement rebuild bounds.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `flight-sql-endpoint`:
  - Configuration: `-1` and `flight.stream-timeout`.
  - Execution governance: streaming mode, and the Flight time ceiling in both modes.
  - Computed fields are completed per group in streaming mode.
  - A new requirement for how a streamed result is paced, cancelled and failed.
- `data-sync`, "A rebuilt request body is readable beside the stored one": on a streamed Flight result, each group of
  rows is one read for the rebuild bounds, and its rebuild statements run while the row statement keeps streaming.
- `structured-query`, "Computed fields are projection-only and completed after the statement runs": on a streamed
  Flight result, a computed field is completed after each group of rows is read.

## Impact

- **Code:**
  - `web/flight`: `AdasFlightSqlProducer` (the streaming loop, polling for readiness, cancellation) and
    `FlightProperties` (`-1`, `streamTimeout`, validation).
  - `service/query`: `StructuredQueryService` and `QueryBudget` (the Flight time ceiling and the streaming
    settings), `StructuredQueryExecutor` (a streaming read beside `materialize`), and `StructuredQueryBuilder` /
    `ReadShaping` (a stated-only outer page in streaming mode).
  - `clickhouse`: `ClickHouseClientWrapper` (a streaming query over client-v2 `query` and its binary reader) and
    `ReplicaRouter` (the re-run on the primary only before the first batch).
- **Configuration:**
  - `FLIGHT_MAX_ROWS` accepts `-1`, and `FLIGHT_STREAM_TIMEOUT` is new. Both get rows in `docs/configuration.md`.
  - `QUERY_BUDGET_SPILL_THRESHOLD` now also bounds a streamed sort.
- **ClickHouse:** a new read-user grant, `SELECT ON system.processes`, needed wherever Flight is enabled for a
  cancel to stop a statement that is still computing and free its slot. Documented in `docs/clickhouse-server.md`.
- **Dependencies:** none new.
- **Operations:**
  - A streamed result holds one `flight.max-concurrent-streams` slot for its whole length, and up to two
    ClickHouse queries: the row statement plus one rebuild statement.
  - With `-1`, a BI query with no `LIMIT` on a large table streams the whole result instead of failing fast.
