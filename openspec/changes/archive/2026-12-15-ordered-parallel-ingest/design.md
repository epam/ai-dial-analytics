## Context

A poll cycle lists its candidate blobs, then ingests them in listed order into one `RunSink`. For each record the
`BlobIngestor` maps every target and adds the rows. The sink holds one `RowBatchSink` per target table and flushes
them in dependency order: the payload table before its source, so that a reader of the grain join never sees a
usage-log row without its payload row. Under `delta`, a flush of the payload table runs `RequestDeltaEncoder.encode`
first. It hashes every chat history, chooses each row's parent in request-time order (from the same flush, then the
path cache, then the table), and rewrites each body against its parent. The path cache learns a flush's paths only
after the insert succeeds.

A profile of one thread ingesting chained conversations under `delta` puts almost all of the time in steps that read
or write one blob, or one row, by itself:

- Decompressing, splitting lines and parsing JSON (`LogParser`).
- Mapping (`MappingEngine`; its registries are filled at construction and read-only afterwards).
- Hashing each history (`Item.of`, `PathHash`) and rewriting each body (`Item.write`).

Choosing parents, serializing rows and the insert calls together take a few percent.

## Goals / Non-Goals

**Goals:**

- Spread the order-independent work over several threads, so one cycle can use several cores.
- Write exactly what one thread writes: the same rows, in the same order, through the same inserts and the same
  ledger entries. Readers that depend on ingest order, and the request-delta links, need no new reasoning.
- Bound the extra memory.

**Non-Goals:**

- Concurrent inserts or several sinks. Both change what is written; see the alternatives below.
- Parallel reading for the reconciliation run, the backfill or the retry sweep. They can use `OrderedBlobReader`
  the same way later.
- Fewer copies per byte (one `String` per line, then a tree, then row maps). That is a separate, complementary
  optimization.

## Decisions

### 1. Read ahead, consume in order

`OrderedBlobReader` takes the cycle's candidate list and a thread count R. It keeps up to R blobs started, in listed
order. Each blob has one worker. The worker reads the blob through `BlobIngestor.read`, the same code the sequential
path runs, and puts chunks of mapped records into the blob's own bounded queue: about 4 MiB of lines per chunk, up to
`sync.ingest-read-ahead-bytes` (default `64MB`: fifteen chunks handed over and a sixteenth waiting). It then puts a terminal
entry: done, with the read's result, or failed, with the exception.

The scheduler thread calls `reader.ingest(listing, sink)` for each candidate in order. That call starts the next
blob, then replays the queued records into the sink through `startBlob`, `add` and `finishBlob`, or `abandonBlob`
and the rethrown exception. These are exactly the calls `BlobIngestor.ingest(listing, sink)` makes, so
`BlobPollingService`'s per-blob error handling, the ledger hand-over, refusal splitting and every flush rule are
untouched.

- **No deadlock.** A worker waits only on its own blob's queue. The blob at the head always has its worker running,
  because blobs are started in the order they are consumed and R workers serve R lanes.
- **Bounded memory.** At most about R × `sync.ingest-read-ahead-bytes`, counted in decompressed line bytes, is held
  ahead, whatever the blob sizes; the mapped rows held are of that order. The sink's batches are held once, as before.
- **Overlap needs the budget to cover a blob.** A worker that holds its budget waits, so while the ingesting thread
  replays one blob the others read only their budget ahead. With blobs much larger than the budget, each blob is
  mostly read by its own thread while it is ingested, and the threads barely overlap. A producer that batches by time
  can write blobs of hundreds of MB; set the budget near a blob's decompressed size there, and size the memory limit
  for R times that.
- **Liveness.** The scheduler thread waits on a lane with a timeout and checks that its worker is still running. A
  worker that ended without handing over its end (an error while handing over, a checked exception thrown past the
  compiler) fails its blob, or the cycle for an `Error`, instead of leaving the cycle waiting for ever.
- **Stalled downloads.** A worker that waits for room holds its blob's download open, half read, while the scheduler
  thread works through earlier blobs, and an idle timeout in the store, a load balancer or NAT can drop it. A read that
  waited (for however short a time) and then fails with an `IOException` a retry could get past, not a corrupt or
  unreadable stream, opens the blob again and skips the records up to the last line it took,
  so the sink sees each record once. It retries at most three times, and only while each open gets further, so a blob
  that is really cut off still fails after one extra read. Buffering each compressed blob first was rejected: it holds
  a whole compressed blob per thread, hundreds of MB for large gzip blobs. A reopen parses and maps the records up to
  the last one taken again, so the blob's result and skipped lines match a clean read; the re-read repeats their
  warnings and line-level counters. Blobs are taken as unchanged once listed: an object rewritten between two opens
  would be read partly from each version.
- **Default budget.** `64MB` covers a whole blob of a producer batching 64 MB, and a per-second blob at tens of MB/s.
  A thread holds no more than its blob, so the default costs nothing where blobs are small.
- **Failure.** A blob that fails part-way hands over the records read before the failure, then the failure. The sink
  sees the same `add` calls, then `abandonBlob`, as on one thread. A failed flush ends the cycle, and `close()`
  cancels the workers still running.
- **Tracing.** Each worker's task is wrapped in the cycle's OpenTelemetry context, so blob reads nest under the
  cycle's span.

### 2. Three phases in the delta encoder

`encode` becomes:

1. **Hash** (parallel): `Item.of` for every row.
2. **Choose** (sequential, request-time order): as before, for each chat item it resolves the parent, records the
   chain node, the link and the learned path. The step that used to depend on the rewrite is whether the row is
   split, because a row left whole carries no parent. That is now decided before the rewrite by `Item#splits`: the
   rewrite re-parses the body this item was hashed from, and parsing is deterministic. So only a row already written
   by an earlier pass (it already carries `request_parent_hash`) is left whole.
3. **Rewrite** (parallel): `Item.write` against the chosen parent. Each rewrite touches only its own row map.

A row map passed twice in one flush is rewritten the second time only after the parallel phase. That keeps the
sequential result, where the second rewrite finds the body the first one stored.

If a rewrite still does not split a row that `splits` predicted it would, the row is stored whole with its path. That
is a valid parent for its children, the same outcome today's code logs as "parsed differently the second time". At
worst the ancestors hint of a later row in the same flush lists one more ancestor, which costs no correctness. The
warning stays.

### 3. Batch-size estimates are worked out where rows are read

`RowBatchSink` counts each row toward `sync.max-batch-bytes` by a conservative estimate of its serialized size, which
walks every character of every body. On the ordered thread that walk became most of the remaining CPU work once
reading moved off it. The estimate depends on the row alone, and a row is not changed between mapping and batching,
so the thread that reads the row works it out (`BlobIngestor.TargetRow`) and the sink takes it as given. The batches
close at the same rows as before.

### 4. One pool for per-row work, one per cycle for blob reads

`IngestParallelism` owns a fixed pool for the encoder's per-row phases (`ParallelWork.forEach` splits the index range
into contiguous slices). Those tasks never block on each other. Blob reads run on a separate pool the reader creates
for the cycle, because a blob worker blocks on its queue. If the two shared one pool, a blocked reader could leave a
flush's per-row slices without a thread. With one thread neither pool exists, and every step runs on the caller's
thread, which is today's code path.

### 5. Settings and metrics

One setting, `sync.ingest-threads` (1–32, default 1), sizes both. It is validated at construction: a value outside
the range fails startup with the property name. The new timer `poll.read.wait` records, per cycle, how long the
scheduler thread waited for records. Compared with `poll.duration`, it tells whether more threads would help.

### 6. A catch-up run never overlaps the job's own fires

`GatedTaskScheduler` skips scheduled runs until the ClickHouse storage phase completes, then runs each cron job whose
fire was skipped once, through `execute`. Spring never overlaps a cron job with itself, because it arms the next fire
only when a run ends. The catch-up runs outside that chain, though, so the next fire could start the job beside it.
For the poller, that means two cycles over the same candidates, sharing the watermark and the seen-set, which are
plain maps. A catch-up cycle draining the restart lookback easily outlasts a short poll interval, and parallel
reading makes overlaps more visible, so the fix ships with this change.

Every run of a cron job, fired or caught up, now goes through one `ExclusiveRun` per scheduled job:

- A run that would start while another run of the job is going is skipped, as Spring skips a fire inside a run.
- A catch-up is dropped when a fire has already started the job after the gate opened, so the job does not run
  twice back to back for nothing.

Making `BlobPollingService.runCycle` itself exclusive would fix only the poller. The daily data-sync and the
aggregate tick go through the same catch-up path.

## Alternatives considered

- **Independent workers, each with its own sink, with inserts serialized.** Simple to build, but:
  - Blobs finish out of order.
  - Each worker's last flush adds inserts and parts per cycle.
  - Under `delta`, a parent waiting in another worker's batch is invisible, so the child becomes a root. In a local
    benchmark the stored payload grew almost in proportion to the worker count.
  - With the inserts serialized, the insert lock became the limit at two workers when bodies are stored whole.
- **Concurrent inserts.** Rows would be committed out of `_ingested_at` order, and readers that page on it can miss
  rows.
- **Partitioning blobs by user scope across sinks.** That keeps delta chains whole, but a blob holds every scope, so
  each blob would still be read by every sink, or split before mapping. It also changes batching and flush counts.

## Risks / Trade-offs

- **CPU and memory.** Each thread can use a core while a backlog drains, and holds up to its read-ahead budget of
  records. Raise the pod's CPU limit along with the threads. Memory grows by up to the budget per thread (64 MiB
  at the default), not by a set of batches per thread.
- **ClickHouse sees the same inserts sooner.** The insert count and the parts per cycle do not grow, but the insert
  and merge rate does while a backlog drains. Watch ClickHouse CPU, memory and parts when raising the threads.
- **The ordered work is the new ceiling.** Choosing parents, the flushes and the inserts stay on one thread. When
  `poll.read.wait` drops near zero, more threads stop helping.

## Migration Plan

Deploy with the default (1); nothing changes. Raise `SYNC_INGEST_THREADS` together with the CPU limit. Roll back by
setting it to 1. Nothing is persisted differently.
