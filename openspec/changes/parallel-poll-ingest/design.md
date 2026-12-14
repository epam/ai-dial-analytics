# Design

## Context

See proposal.md, "Why". The current shape of a poll cycle (`BlobPollingService.runCycle`):

- The scheduler thread lists the active prefixes, filters candidates through the in-memory seen-set and
  the ingest ledger, and calls `BlobIngestor.ingest(listing, sink)` on each candidate in listing order.
- One `RunSink` per cycle holds a `RowBatchSink` per target table. `RunSink` is single-threaded by contract.
  It tracks the blob being read (`startBlob` / `finishBlob` / `abandonBlob`), flushes enrichments ahead of
  their source, splits a refused batch by blob, and hands written blobs to the ledgers.
- `UsageLogWriter.insert` blocks the calling thread on `insert(...).get()`. While a batch is in flight, the
  cycle neither reads nor parses.
- These are already shared by paths that run concurrently (the poller, the scheduled run, a backfill, the
  retry sweep), so they are safe for concurrent callers:
  - `IngestFailureService`: its unwritten queue is synchronized.
  - `ClickHouseIngestLedger`.
  - `RequestDeltaStages`: one encoder per payload table, with a synchronized `PathCache`.
- Rows of the three ingest targets get their version on the server: `_ingested_at DEFAULT now64(3)` on
  `dial_usage_log` and `rate_analytics`, `_updated_at` on `dial_usage_log_payload`. Enrichment scans, Class-1
  windows and aggregate refreshes page those sources on `(_ingested_at, event_id)` and stay a safety lag behind
  `now` (`ENRICHMENT_SCAN_SAFETY_LAG`, `AGGREGATE_SAFETY_LAG`, default `5s`). That is exactly-once only if no row
  becomes visible after the cursor has passed its version. `clickhouse-replication` states the condition: the safety
  lag must exceed clock skew, plus the longest insert, plus the sync time.
- The writer's `Client` is built without `setMaxConnections`, so it uses client-v2's default pool. The
  scheduled run, a backfill, the retry sweep, the ledgers, the delta lookups and the row endpoints share
  that pool.

## Goals / Non-Goals

**Goals:**

- A poll cycle uses up to `poll.workers` threads to read, parse, map and insert. With `1` it keeps today's
  path, threads included.
- Every rule of the poll cycle holds unchanged across workers: watermark, seen-set, ledger hand-over,
  failure recording, flush order and refusal splitting.
- No ordering guarantee a reader of the ingest tables relies on becomes weaker. See "Ordering analysis".

**Non-Goals:**

- Parallelizing within one blob. A blob is still parsed on one thread.
- Making one worker's insert asynchronous to its own parsing. See Decision 4.
- Parallelizing the reconciliation run, backfill or the retry sweep.
- Coordinating replicas: a per-blob claim or lease so that replicas split the work is a separate change.
- Reducing per-byte parse cost (fewer copies, one body parse per record). That is a separate change,
  which should start from a profile.

## Ordering analysis

Running blobs on several workers changes three orders: the order in which blobs finish, the order in which batches
are written, and which rows share a batch. Each order-sensitive consumer was checked against this.

| Depends on order | With several workers | Verdict |
|---|---|---|
| Incremental readers of `dial_usage_log` and `rate_analytics` (enrichment scan, Class-1 window, aggregate refresh) page on `_ingested_at` behind a safety lag. | Two concurrent inserts can commit out of version order. A slow insert that began before a fast one commits after it, with earlier versions. A scan that ran in between has already moved its cursor past them, so its rows are **skipped for good**. With one worker the poller's inserts never overlap, so this never happens; it can only happen with another path, such as the daily run or a backfill. With `n` workers it is routine whenever an insert outlasts the safety lag. On ClickHouse 26.8, an insert of more than 10 MiB is parsed in parallel: each chunk is stamped as it arrives, but none is visible until the whole insert commits. So a batch on the order of 100 MiB backdates its rows by the time it takes to stream, and under CPU contention that can exceed the default `5s`. `ParallelPollIngestIntegrationTest` reproduces the skip once the permit is removed. | **Regression.** Prevented by Decision 3. |
| Payload row visible no later than its usage-log row ("A record is written for all of its targets or for none", `RunSink` flush order). | All of a record's rows live in one worker's sink, and that sink still flushes the enrichment first. | Holds. |
| Request-delta parent: a stored or same-flush chat request. | `PathCache` is updated only after the insert succeeds (`Encoding.written()`), and the table lookup reads only committed rows. A parent in another worker's unwritten batch is missed, and the child is stored as a root. | Storage only. A child never names an unstored parent, so the rebuild invariant holds. |
| Body-hash carrier: a strictly earlier `request_time`, in the same insert or stored. | Decided by `request_time`, not arrival. A carrier in another worker's unwritten batch is missed, and the row becomes a carrier too. | Storage only. |
| Row replacement on duplicates (`ReplacingMergeTree` by `_ingested_at` / `_updated_at`) | The same record in two blobs (a producer retry) can be read by two workers. Whichever insert is later wins, as it would across cycles today. Both versions are valid rows. | Holds. |
| Ingest ledger, failure ledger and retry sweep | Keyed by blob, and written from the hand-over after the blob's rows are written. The failure dedup map is touched only by the coordinator. | Holds. |
| Poll watermark and seen-set | Computed from the listing by the coordinator, and committed only after every worker joins. | Holds. |
| Settled-partition force merge, TTL | Depend on part age and day, not on insert order. | Holds. |

## Decisions

### 1. One `RunSink` per worker, not a shared concurrent sink

Each worker owns a `RunSink` built by `BlobIngestor.newHandOverSink` for the cycle. It takes blobs one at a
time from a shared queue of the cycle's candidates and drives the sink exactly as the sequential loop does
today. `RunSink`, `RowBatchSink` and `BlobIngestor` keep their single-threaded contracts and need no change.

Why this works:

- All of a record's rows are mapped and added by the thread that reads its blob, so they land in one
  worker's sink. Enrichment-before-source flush order is a per-sink property, so it still holds.
- A refused blob's rows are discarded within the sink that holds them, and only that sink holds them.
- Hand-over is per sink. Each worker's callback records its own written blobs, which is what happens today when
  a batch fills mid-cycle.

Alternatives considered:

- **A shared, synchronized `RunSink` fed by parser threads.** The sink tracks one blob being read at a time
  (`reading`, `readingTables`), so several concurrent reads would need per-thread read state. A flush would
  either hold the lock through the insert, which serializes the very wait we want to overlap, or release it
  partway, which races refusal splitting against new rows. Rejected: it rewrites the class whose
  invariants are most delicate.
- **Parse in parallel, write on one thread.** Workers would hand mapped rows to a single writer through a
  bounded queue. Inserts would stay serialized, and the writer would have to track several open blobs, which
  is the same rewrite as above. Rejected.
- **A fixed blob-to-worker assignment (round-robin).** One large blob would hold up the blobs queued behind it
  on its worker. A shared queue balances by blob size for free. Rejected.

### 2. The coordinator keeps all per-cycle state; workers return results

The scheduler thread still lists blobs, filters them and computes `maxSeen`. It then puts the candidates on a
queue in listing order and starts `min(poll.workers, candidates)` workers. Each worker returns its counters,
the blobs that failed with their errors, its refused blobs, the blobs it read in full and its unflushed sink. The
coordinator turns the failed blobs into failure events, skipping a version `failureRecorded` already holds, so
workers never read that map. Nothing else crosses threads:

- `recentlyIngested`, `failureRecorded` and the watermark are touched only by the coordinator, after every worker
  has joined, so they stay plain `HashMap`s and a `volatile` field.
- The hand-over callback runs on the worker thread. It calls `failures.recordHandOver`, which is already
  thread-safe, and collects refused blobs into a per-worker list rather than the shared one it appends to today.

The end of the cycle keeps today's order:

1. Every worker has joined.
2. If any worker raised a `FlushException`, the cycle fails.
3. Otherwise, the cycle's new blob failures are recorded in one append.
4. The workers' sinks are flushed, in parallel on the pool, and their final hand-overs run.
5. The seen-set is updated, the watermark advances, and the seen-set is pruned.

One write failure fails the cycle and holds the watermark, as it does today.

A `FlushException` on one worker sets a cycle-wide stop flag. The other workers take no further blob, and the
coordinator skips steps 3 to 5. Two things are left as they are:

- Blobs that are partly read finish their current read. The flag is checked between blobs, not inside the parse
  callback, so an abort can never be mistaken for a read fault of the blob in hand.
- Blobs already handed over stay recorded, exactly as mid-cycle hand-overs are today.

**Tracing.** Worker tasks are wrapped with the OpenTelemetry `Context` current at submission. Their blob and
insert CLIENT spans then nest under the cycle's INTERNAL span instead of starting new traces.

**Threads.** The pool is a fixed `ThreadPoolExecutor` of `poll.workers` platform threads named
`poll-ingest-<n>`, created once with the bean and shut down on context close. With `poll.workers` = `1` there is
no pool: the coordinator runs the single worker inline, so the default path keeps today's thread and stack.
Platform threads are chosen over virtual ones because the work is CPU-bound parsing, and the pool size is the
bound being configured.

### 3. One insert permit: the poller's target-table inserts never overlap

The poller holds one fair `Semaphore(1)` for the whole cycle. A worker acquires it around each target-table
insert only: the `UsageLogWriter.insert` call inside `RowBatchSink.flush`, including each sub-insert of a split.
The permit is reached through the writer the cycle hands to `newHandOverSink`, a thin wrapper, so
`RowBatchSink` and `RunSink` stay unchanged.

**Outside the permit:** reading, parsing, mapping, the request-delta stage (its parent and carrier lookups are
reads), the hand-over and its ledger writes. None of these writes a cursor-scanned table.

The poller's inserts into a scanned table therefore commit in the same order as their versions, as they do with
one worker. The ordering regression in the table above cannot occur. The overlap the change is after remains:
while one worker inserts, the other `n − 1` read and parse, and in the measured profile parsing is where the
thread's time goes.

**The cost:** the poller's insert throughput stays at one insert at a time, as today. The insert-wait timer
(Decision 8) shows whether the permit becomes the bottleneck.

Alternatives considered:

- **Concurrent inserts, with a documented safety lag above the longest insert.** This is correct only while an
  operator-tuned bound holds. A violation loses rows silently, and nothing would detect it. Rejected as the default.
  It can be offered later, behind its own setting, once `clickhouse insert` span durations show the headroom.
- **Client-assigned `_ingested_at`.** Stamping each row in ADAS at flush time does not fix the problem, because
  visibility still trails the stamp by the insert's duration. It would also change a column every reader
  depends on. Rejected.
- **A permit per table.** Batches of different tables don't interleave on a cursor axis, so this would be
  correct. But one worker's flush already inserts its tables in sequence, so it gains little and needs more locks.
  Rejected for now.

### 4. Overlap comes from the workers, not from an asynchronous flush

When one worker blocks on its insert, or waits for the permit, the other `n − 1` keep parsing. That is the overlap
the change is after.

Making each sink's flush asynchronous, so that one worker parses into fresh buffers while its last batch is in
flight, was considered and deferred. Four problems:

- Refusal splitting discards the refused blob's rows from the live buffers, which would then be filled on another
  thread.
- A source flush would have to wait for its enrichment's insert to complete.
- The hand-over would run off the worker thread.
- Each sink would hold two batches, doubling the per-worker memory bound.

If a profile with several workers shows them idle on inserts, that can be its own change.

### 5. `sync.max-batch-bytes` stays per sink and is not divided by the worker count

Every worker's batches use the configured row and byte bounds unchanged.

- **Rejected: dividing the byte bound by `poll.workers`.** It would keep the poller's total open batch at today's
  ceiling. But with records on the order of a MiB, it cuts rows per insert by the same factor and multiplies
  inserts, and so parts, per table. Part pressure is the scarcer resource on the store. Heap is the
  operator's to size.
- `docs/configuration.md` already says to budget `SYNC_MAX_BATCH_BYTES` "per target per in-flight run". A
  worker is an in-flight run for that purpose.
- With default `1` nothing changes. Raising `POLL_WORKERS` means checking the heap. The spec states that
  memory grows with the worker count.

### 6. `poll.workers` is validated, 1–16, default 1

`PollProperties` gains `int workers`. The record becomes `@Validated` with `@Min(1) @Max(16)`, so an
out-of-range value fails startup with Spring's binding error naming `poll.workers`. A second record constructor
without `workers` (defaulting to `1`) keeps the many test call sites that build `PollProperties` positionally
compiling unchanged.

Why the cap is 16: past that, the single insert permit and the per-worker heap become the bottleneck long
before cores do.

Why the default is 1: it keeps existing deployments' memory and part rate exactly as they are, and raising it
is an explicit sizing decision.

### 7. The writer pool admits the poller's concurrent writer-side calls

Inserts are serialized, but each worker's delta lookups and ledger writes are not, and all of them go through the
writer client. `UsageLogWriter` builds that client with an explicit `setMaxConnections` of `poll.workers + 8`, but
never fewer than client-v2's own default (`10`). The fixed margin covers the scheduled run, a backfill, the retry
sweep and the row endpoints. The floor keeps the pool every writer-side caller had before: without it, the default of
one worker would size the pool at `9`, one connection fewer than the client gave before workers existed. A unit test
pins both the floor and the growth to `16 + 8`.

### 8. Metrics

- **Two new gauges:**
  - `poll.workers`: configured.
  - `poll.workers.busy`: an `AtomicInteger` incremented around each blob's ingest.
- **One new timer**, `poll.insert.wait`: the time a worker waits for the insert permit.
- **Existing counters** (`poll.blobs.*`, `poll.rows.*`) are summed from the worker results and incremented
  once per cycle, as today.
- **`poll.rows.inserted`** is summed over every worker sink's `insertedByTable()`.

No per-worker tags: worker identity carries no meaning across cycles.

## Risks / Trade-offs

- **[The insert permit caps the poller's write rate]** If inserts, not parsing, are what limits ingest, more
  workers will not help. → `poll.insert.wait` and `poll.workers.busy` make this visible. Lifting the permit is a
  separate, opt-in change (Decision 3, alternatives).
- **[Pre-existing: other paths still overlap the poller]** The daily run, a backfill or the retry sweep can insert
  while the poller does, as they can today. → This change neither makes that worse nor fixes it. It is the
  condition `clickhouse-replication` already documents.

- **[Heap grows with `poll.workers`]** Each worker holds a line buffer, a parse tree and up to one open batch per
  target. → The default is `1`. The spec and the property description say memory scales with workers, and the
  rollout raises workers together with the memory limit.
- **[More parts per table]** At the end of a cycle each worker flushes its own partial batches, so a quiet
  cycle issues up to `poll.workers` inserts per target where it issued one. → Inserts stay bounded by workers ×
  targets per cycle. Under load, batches fill on the byte bound, as with one worker. `clickhouse.inserts` per
  table shows the effect.
- **[Request-delta storage]** A follow-up turn whose parent sits in another worker's unwritten batch is stored
  as a root, and a repeated large body as an extra carrier. → It costs storage only, the same as with
  concurrent ingest paths or replicas today. The spec states it.
- **[Order of completion]** Blobs no longer finish in listing order. → Nothing depends on it: the watermark is
  computed from the listing, and the ledger and failure ledger are keyed by blob.
- **[Thread leak on shutdown mid-cycle]** → The pool shuts down on context close. An interrupted worker
  fails its blob or flush, and the cycle fails with the watermark held, which is the same outcome as a crash
  mid-cycle today. Blobs that failed because the pool was shut down under them are not recorded in the failure
  ledger: the coordinator checks the pool before it records the cycle's blob failures. A coordinator interrupted
  while workers still run leaves their results uncounted rather than reading them from a running thread.
- **[One huge blob]** A cycle with a single large blob gains nothing. → Accepted. Blob size is the producer's
  batch setting, and parallelism within a blob is a non-goal.

## Migration Plan

- No migration and no breaking change. The default `POLL_WORKERS=1` behaves as today.
- To enable: raise the pod's memory limit for the additional workers' open batches and parse buffers, set
  `POLL_WORKERS` to roughly the pod's CPU count, and watch `poll.workers.busy`, `poll.insert.wait`,
  `poll.watermark.lag.seconds` and `clickhouse.inserts`.
- Rollback: set `POLL_WORKERS=1`. Nothing is persisted per worker.
- Keep a single replica: this change does not make replicas split the work.

## Open Questions

None. client-v2's default pool is `10`, below what sixteen workers need, so Decision 7 sets the limit, with the
default as its floor.
