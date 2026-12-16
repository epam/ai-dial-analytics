## 1. Setting and pools

- [x] 1.1 Add `sync.ingest-threads` (`${SYNC_INGEST_THREADS:1}`) to `application.yml` and one row to `docs/configuration.md`
- [x] 1.2 Add `configuration/IngestParallelism`: validates 1–32, owns a fixed pool for per-row work (none with one
      thread), implements `ParallelWork.forEach` over contiguous slices, waits for every slice and rethrows the first
      failure
- [x] 1.3 Add `sync/delta/ParallelWork` with a `SEQUENTIAL` default, so the encoder needs no Spring type

## 2. Ordered read-ahead

- [x] 2.1 `LogParser`: a `SizedRecordConsumer` overload that reports each line's byte length
- [x] 2.2 `BlobIngestor.read(name, RecordRows)`: the per-record read, map and dedup-key check, shared by the
      sequential `ingest` and the reader
- [x] 2.3 `service/OrderedBlobReader`: a sliding window of R blobs in listed order, one bounded chunk queue per blob,
      replay into the sink with the sequential call sequence, cancellation on `close()`, wait time, worker tasks
      wrapped in the cycle's trace context
- [x] 2.4 `BlobPollingService`: collect the cycle's candidates first, then ingest them in order through the reader
      when threads > 1; record `poll.read.wait`
- [x] 2.5 Work out each row's batch-size estimate where the row is read (`BlobIngestor.TargetRow`), and pass it through
      `RunSink.add` to `RowBatchSink.offer`, so the ordered thread no longer walks every body to size its batches
- [x] 2.6 `sync.ingest-read-ahead-bytes` (`IngestParallelism`, default `64MB`, `8MB`–`1GB`): the read-ahead budget per
      reading thread, in chunks, so blobs larger than three chunks can still overlap
- [x] 2.7 `OrderedBlobReader`: wait on a lane with a liveness check, so a worker that ends without its end fails the
      blob; open a blob again after a read that waited and then failed with an `IOException`, skipping the lines taken

## 3. Request-delta stage

- [x] 3.1 `RequestDeltaEncoder.encode`: hash in parallel, choose parents in order with the split decided by
      `Item#splits`, rewrite in parallel; a row passed twice is rewritten after the parallel phase
- [x] 3.2 `RequestDeltaStages` passes `ParallelWork` to every encoder

## 4. Catch-up overlap

- [x] 4.1 `GatedTaskScheduler`: every run of a cron job, fired or caught up, goes through one `ExclusiveRun`; a run
      that would overlap is skipped, and a catch-up is dropped when a fire already ran the job after the gate opened
- [x] 4.2 `GatedTaskSchedulerTest`: a catch-up longer than the fire interval never has a second run beside it (fails
      on the previous scheduler); `ExclusiveRun` skips an overlapping run and drops a redundant catch-up
- [x] 4.3 `clickhouse-replication` spec delta: the no-overlap rule and its scenario

## 5. Tests

- [x] 5.1 `OrderedBlobReaderTest`: fourteen blobs of interleaved growing conversations, a malformed line, a blob cut
      part-way, batches of nine rows; one thread and four threads give equal rows, insert calls and per-blob outcomes
- [x] 5.2 The existing encoder, ingest and poller tests pass unchanged
- [x] 5.3 `BlobPollingServiceTest`: an out-of-range `sync.ingest-threads` is refused naming the property, and a cycle
      read ahead records `poll.read.wait`
- [x] 5.4 `BlobPollingServiceTest`, read ahead on four threads: a corrupt blob between good ones is skipped and recorded,
      and a flush failing mid-cycle fails the cycle, records only the blobs already written, and the next cycle ingests
      the rest

## 6. Verification

- [x] 6.1 Local benchmark in `whole` and `delta` mode with 1, 2, 4 and 8 threads: throughput, CPU, heap,
      `poll.read.wait`, and in `delta` the same roots and stored size as with one thread
- [x] 6.2 `./gradlew clean build`
