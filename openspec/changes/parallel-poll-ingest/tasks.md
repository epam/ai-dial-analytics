# Tasks

## 1. Worker count property

- [x] 1.1 Add `workers` to `PollProperties` with `@Validated`, `@Min(1)` and `@Max(16)`, plus a constructor without it that defaults to `1`, and bind `poll.workers: ${POLL_WORKERS:1}` in `application.yml`. Verify with a binding test: an absent value reads `1`, `0` and `17` fail context startup naming `poll.workers`, and the existing positional `new PollProperties(...)` call sites compile unchanged.
- [x] 1.2 Add the `POLL_WORKERS` row to the poller table in `docs/configuration.md`: one line, range `1`–`16`, and a note that heap grows per worker. Keep the cells aligned and verify the table still renders.

## 2. Parallel poll cycle

- [x] 2.1 Split `BlobPollingService.runCycle` into a coordinator and a worker loop (design Decisions 1–2). The coordinator lists and filters candidates and computes `maxSeen` exactly as today. Each worker takes blobs from a shared queue, drives its own `RunSink` from `newHandOverSink`, and returns its counters, failed blobs with errors, refused blobs, the blobs it read in full and its unflushed sink. With `workers = 1`, the worker runs inline on the scheduler thread. Verify that every existing `BlobPollingServiceTest` case passes unchanged with one worker.
- [x] 2.2 Implement the end of the cycle in today's order: join every worker, fail the cycle on any worker's `FlushException`, record the new blob failures (filtered through `failureRecorded`), flush the workers' sinks in parallel, then commit the seen-set, advance the watermark and prune. Add a cycle-wide stop flag that is checked between blobs. Verify with `BlobPollingServiceTest` cases at `workers = 4`:
  - every blob of ten is ingested exactly once and the watermark advances;
  - a corrupt blob is recorded once and the rest are ingested;
  - an insert failure on one worker means no blob starts after it, no final flush runs, the watermark holds, and unwritten blobs are not recorded in the ledger;
  - a blob that keeps failing is recorded once per version across cycles.
- [x] 2.3 Add the cycle's insert permit (design Decision 3): the poller hands `newHandOverSink` a writer wrapper that holds one fair `Semaphore(1)` around each target-table insert, sub-inserts of a split included. Delta lookups, ledger writes and hand-overs stay outside it. Verify with a `BlobPollingServiceTest` case at `workers = 4`, where a stub writer blocks on a latch: no two inserts are ever in flight at once, and the other workers keep calling the ingestor meanwhile.
- [x] 2.4 Create the fixed `poll-ingest-<n>` pool with the bean, shut it down on context close, and wrap worker tasks with the current OpenTelemetry `Context`. Verify with a test that a worker's blob span has the cycle's span as parent, and that closing the context leaves no `poll-ingest-` thread alive.
- [x] 2.5 Add a concurrency test that ingests blobs with a stub ingestor and a latch, and asserts that at most `poll.workers` blobs are in flight at once and that the next cycle does not start before the last worker finishes.

## 3. Writer capacity and shared collaborators

- [x] 3.1 Read client-v2's default `maxConnections`. If it is below `16 + 8`, have `UsageLogWriter` set `setMaxConnections(poll.workers + 8)`. Otherwise pin the default in a unit test (design Decision 7). Verify with that test.
- [x] 3.2 Check that the hand-over path is safe for concurrent callers within one cycle. That path is `IngestFailureService.recordHandOver`, `ClickHouseIngestLedger` writes, and `RequestDeltaStages` encoders with their `ClickHouseParentLookup`. Fix any unsynchronized shared state (none found: per-call state, final references, and a synchronized `PathCache`). Verify with the 5.1 integration test, whose three workers hand over concurrently into the real ledger, which then records every blob once.

## 4. Metrics

- [x] 4.1 Register the `poll.workers` and `poll.workers.busy` gauges and the `poll.insert.wait` timer, and sum `poll.blobs.*`, `poll.rows.*` and `poll.rows.inserted` across workers once per cycle. Verify in `BlobPollingServiceTest` with a `SimpleMeterRegistry`: a nine-blob cycle on two workers increments `poll.blobs.ingested` by nine, the busy gauge reads the number of blocked workers while a latch holds them, and `poll.insert.wait` records a sample when a worker waits on the permit.

## 5. Integration

- [x] 5.1 Add an integration test (extending `AbstractClickHouseIntegrationTest`, building the poller directly as `IngestLedgerIntegrationTest` does, so no new Spring context) that ingests several blobs at `workers = 3`. Verify that each target table holds every record once, that each `dial_usage_log` row has its `dial_usage_log_payload` row, and that the ingest ledger records every blob.
- [x] 5.2 Add an integration case where a keyset reader pages `dial_usage_log` on `(_ingested_at, event_id)` with no safety lag, as the enrichment scan does, while a `workers = 3` poll cycle ingests and a writer wrapper stalls one insert after more than 10 MiB of it has been sent. Verify that every ingested `event_id` is returned exactly once. Then remove the permit and confirm the test catches a skipped row, so it guards the ordering rule.
- [x] 5.3 Add a `delta`-mode integration case where a chat request and its follow-up land on different workers. Verify that whichever is written first, both rows rebuild to their exact histories through `request_body_full`.

## 6. Verification

- [x] 6.1 Run `perl .claude/skills/pr-ready/openspec-validate.pl parallel-poll-ingest` and `perl .claude/skills/pr-ready/hygiene-sweep.pl development`, and verify both are clean.
- [x] 6.2 Run `./gradlew clean build` and verify that it passes.

## Workflow follow-up

- Measure under a sustained ingest load at `POLL_WORKERS` `1`, `2` and `4` with matching memory limits, comparing watermark lag and pod CPU against the single-worker baseline.
- Archive the change once review is complete.
