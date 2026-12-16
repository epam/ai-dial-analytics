## Why

The poller ingests a cycle's blobs on one thread, and that thread is CPU-bound: decompressing, splitting lines and
parsing JSON take most of it, and under `sync.request-body-mode=delta` hashing and rewriting chat histories take
most of the rest. Inserting into ClickHouse is a small share. A deployment whose log volume outgrows one core falls
behind, and adding CPU to the pod does not help, because one thread uses one core.

Running whole blobs on independent workers, each with its own batches, would spread the work but change what is
written. Blobs would finish out of order. Each worker's final flush would add inserts and parts. A follow-up turn
whose parent sits in another worker's unwritten batch would be stored as a new root, so `delta` storage would grow
with the worker count. Every reader that depends on ingest order would need checking again.

The work that can run in parallel does not depend on order: each blob is read, parsed and mapped by itself, and each
body is hashed and rewritten by itself. Only batching, choosing a parent, inserting and recording the ledger depend
on order, and they are a small part of the work.

## What Changes

- New setting `sync.ingest-threads` (`SYNC_INGEST_THREADS`, default `1`, between `1` and `32`).
- With more than one thread, the poller reads a cycle's blobs ahead on that many threads: each blob is read,
  decompressed, parsed and mapped by one thread, in bounded chunks. The scheduler thread still feeds the cycle's
  one sink with the blobs in listed order and each blob's records in line order. Batching, flush order, parent
  resolution, the inserts, the ledger and failure handling are unchanged. A blob that fails part-way is abandoned
  after the records read before the failure, as today.
- The request-delta stage hashes each row's history and rewrites each row's body on the same threads. It still
  chooses parents one row at a time, in request-time order, on the flushing thread. Whether a row will be split is
  known before any body is rewritten, so the choices do not wait for the rewrites.
- What is written does not depend on the setting: the same rows, in the same order, through the same inserts.
  The only difference is the server-assigned `_ingested_at`.
- New timer `poll.read.wait`: how long a cycle's scheduler thread waited for blobs not read yet. Most of a cycle
  spent waiting means reading is the limit, and more threads help. Little waiting means the ordered work or the
  inserts are the limit.
- Fix: after a start whose storage phase skipped a cron fire, the catch-up run could overlap the job's next fire.
  For the poller, that is two cycles ingesting the same blobs at once and sharing the watermark and seen-set. With
  a cycle longer than the poll interval, which is likely while a restart's lookback drains, every blob was ingested
  twice. A catch-up and the job's own fires now never run at the same time.
- The reconciliation run, the backfill and the retry sweep read blobs on one thread, as today. Their delta stage
  uses the threads, since they share the encoders.

## Capabilities

### New Capabilities

### Modified Capabilities

- `clickhouse-replication`: a cron job's catch-up run after the storage phase never overlaps its own fires.
- `data-sync`: the poller can spread a cycle's reading and its request-delta work over several threads without
  changing what it writes. Adds the `poll.read.wait` metric.

## Impact

- Code: `configuration/GatedTaskScheduler`, `service/BlobPollingService`, `service/BlobIngestor`, new
  `service/OrderedBlobReader`, new `configuration/IngestParallelism`, `service/RequestDeltaStages`, `sync/delta/RequestDeltaEncoder`, new
  `sync/delta/ParallelWork`, `sync/LogParser`.
- Configuration: two new properties, `sync.ingest-threads` and `sync.ingest-read-ahead-bytes`. `application.yml` and
  `docs/configuration.md` gain one line for each.
- Resources: more threads use more CPU, about one core each while a backlog drains. They also hold more memory:
  each thread reading ahead holds up to `sync.ingest-read-ahead-bytes` (default 64 MiB). The cycle's batches are
  still held once, as today.
  ClickHouse receives the same inserts, sooner, so it sees the same insert and merge work in a shorter time.
- No schema, migration or API change. With the default of one thread, ingest runs as before; only the catch-up fix
  applies.
