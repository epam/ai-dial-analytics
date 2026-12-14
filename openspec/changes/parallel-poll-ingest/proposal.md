# Proposal

## Why

The near-real-time poller ingests a cycle's blobs one after another on a single thread: download,
decompress, parse, map, then a batch insert that blocks the thread until ClickHouse answers. Under a
sustained load of large records that thread is the ceiling. The pod is busy, yet most of its cores sit
idle, and giving it more CPU mostly gives the garbage collector room. A second replica is no answer either:
replicas do not split the work, so both would ingest the same blobs. The cycle must be able to use more than one core
before more CPU can raise ingest throughput.

## What Changes

- The poller ingests a cycle's selected blobs on a bounded pool of workers instead of one at a time. Each
  worker runs the existing parse → map → batch-insert pipeline on the blobs it takes, with its own open
  batches, so while one worker waits on an insert the others keep parsing.
- The workers still insert into the target tables one at a time. Incremental scans, Class-1 windows and
  aggregate refreshes page on the server-assigned `_ingested_at`, and they are exactly-once only if the poller's
  rows become visible in version order. Overlapping inserts would break that whenever an insert outlasts the
  safety lag, losing rows silently. Parallelism comes from reading and parsing while another worker inserts.
- New property `poll.workers` (`POLL_WORKERS`): the number of workers a poll cycle uses, default `1`, which
  keeps today's sequential behaviour. A value outside the validated range fails startup.
- A cycle still ends only when every worker has finished. Its rules stay as they are: the watermark advances only if
  every worker succeeded, a failed write in any worker fails the whole cycle and holds the watermark, one bad blob
  is still counted, recorded and skipped, and no cycle starts while another is running.
- Batching is per worker. Rows accumulate across the blobs one worker takes and flush on the existing
  row and byte bounds, once more when the cycle ends, so `sync.max-batch-bytes` bounds each worker's
  open batch per target, and the poller's buffered rows scale with the worker count.
- New metrics: the configured worker count, the number of workers ingesting a blob, and the time workers wait
  for their turn to insert.
- Unchanged: the scheduled reconciliation run, backfill, and the retry sweep stay sequential. Any
  insert pipelining beyond what parallel workers give is also out of this change.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`: the poller ingests a cycle's blobs on a configurable, bounded number of workers whose
  target-table inserts never overlap (new requirements), and "Batched inserts via a dedicated writer credential" changes from one set of shared
  batches per run to one set per worker within a poll cycle.

## Impact

- Code: `BlobPollingService` (cycle split into a coordinator and workers), `PollProperties` (new
  validated `workers` component), the poller's metrics; `RunSink` and `BlobIngestor` stay
  single-threaded, one instance per worker. The ingest ledger, the failure ledger and the request-delta
  stages are already shared by concurrent ingest paths, but each is checked for concurrent callers inside one
  cycle. The writer client's connection limit must admit the workers' concurrent lookups and ledger writes beside the other paths.
- Config: `poll.workers` / `POLL_WORKERS`, documented in `docs/configuration.md`'s poller table.
- Memory: each worker holds its own line buffer, parse tree and open batches, so heap demand grows with
  `poll.workers`. The default of `1` leaves existing deployments unchanged.
- ClickHouse: the poller still issues one insert at a time. A quiet cycle can end with up to `poll.workers`
  final inserts per target instead of one. With `1` worker nothing changes.
- No `/v1` endpoint, catalog schema or migration changes.
