# Spec Delta

## ADDED Requirements

### Requirement: A poll cycle ingests its blobs on a bounded number of workers

The poller SHALL ingest the blobs a cycle selects on at most `poll.workers` workers at once. Each worker
SHALL run the same parse → map → batch-insert pipeline, and each selected blob SHALL be ingested by exactly
one worker. The cycle SHALL end only when every worker has finished. Its outcome SHALL be judged across all
workers by the rules of "Near-real-time polling ingestion". The order in which blobs finish is not specified.

#### Scenario: One worker ingests sequentially

- **WHEN** `poll.workers` is `1`, or the property is absent, and a cycle selects three blobs
- **THEN** the poller ingests them one after another, as it did before workers existed

#### Scenario: Several workers ingest a cycle's blobs concurrently

- **WHEN** `poll.workers` is `4` and a cycle selects ten blobs
- **THEN** at most four blobs are being ingested at any moment, every one of the ten is ingested exactly once, and
  the watermark advances to the greatest last-modified time observed once all ten have finished

#### Scenario: A bad blob on one worker does not stop the others

- **WHEN** `poll.workers` is `4` and one of a cycle's blobs is corrupt
- **THEN** that blob is counted, recorded in the failure ledger and skipped, the other workers ingest the remaining
  blobs, and the watermark advances

#### Scenario: A failed write on one worker fails the cycle

- **WHEN** `poll.workers` is `4` and a batch insert of one worker fails because ClickHouse is unavailable
- **THEN** no worker starts another blob, the cycle writes no final batch, the watermark holds, the blobs whose rows
  were not all written are not recorded in the ingest ledger, and the next cycle ingests them again

#### Scenario: A cycle does not overlap the next while a worker is busy

- **WHEN** a cycle's last worker is still ingesting a blob at the time the next cycle is scheduled
- **THEN** the next cycle does not start until that worker has finished and the cycle has ended

#### Scenario: A record's rows stay with one worker

- **WHEN** `poll.workers` is `2` and a record yields a `dial_usage_log` row and a `dial_usage_log_payload` row
- **THEN** both rows are batched by the worker ingesting the record's blob, and the payload row is written no later
  than its usage-log row, as with one worker

### Requirement: The poller's workers insert into target tables one at a time

At most one batch insert into an ingest target table SHALL be in flight from the poller at any moment, whatever
`poll.workers` is. Workers SHALL keep reading, parsing and mapping while another worker's insert is in flight.
The poller's rows of a target table SHALL therefore become visible in the order of their `_ingested_at`, as
with one worker.

#### Scenario: Two full batches do not insert concurrently

- **WHEN** `poll.workers` is `2` and both workers fill a `dial_usage_log` batch at the same time
- **THEN** one batch is inserted, and the other worker's insert starts only after the first has completed

#### Scenario: A worker parses while another inserts

- **WHEN** `poll.workers` is `2` and one worker's batch insert is in flight
- **THEN** the other worker continues reading and mapping its blob, and blocks only when its own batch is due

#### Scenario: An incremental scan skips no poller row

- **WHEN** `poll.workers` is `4`, a pipeline scans `dial_usage_log` on `(_ingested_at, event_id)` while the poller
  ingests, and one poller insert takes longer than the scan's safety lag
- **THEN** no other poller insert into `dial_usage_log` commits while it is in flight, so the scan's cursor never
  passes a poller row that is not yet visible, and every row is returned exactly once, as with one worker

### Requirement: The poller's worker count is validated at startup

`poll.workers` SHALL be an integer from 1 to 16, and its default SHALL be `1`. A value outside that range SHALL
fail startup, naming the property. The setting SHALL bound the poller only. The scheduled reconciliation run,
backfill and the retry sweep SHALL keep ingesting one blob at a time.

#### Scenario: An out-of-range worker count fails startup

- **WHEN** the service starts with `POLL_WORKERS=0` or `POLL_WORKERS=17`
- **THEN** startup fails with an error naming `poll.workers`

#### Scenario: The reconciliation run is unaffected

- **WHEN** `poll.workers` is `4` and the scheduled reconciliation run ingests a day
- **THEN** it ingests that day's blobs one after another

### Requirement: Concurrent workers cost request-delta storage only

Under `whole-with-path` or `delta`, a parent chat request, or a body-hash carrier, that only another worker's
unwritten batch holds SHALL NOT be consulted, as for another instance's concurrent insert. The row SHALL be
stored as a root or a carrier. Correctness SHALL not depend on which worker ingests which blob.

#### Scenario: A child ingested beside its parent is stored as a root

- **WHEN** `poll.workers` is `2` under `delta`, a blob holding a chat request and a blob holding its follow-up
  turn are ingested by different workers in one cycle, and the follow-up's batch is written before its parent's
- **THEN** the follow-up is stored as a root carrying its whole body, and both rows rebuild to their exact histories

#### Scenario: A parent written by another worker earlier is found

- **WHEN** `poll.workers` is `2` under `delta` and the batch holding a chat request was written by one worker
  before another worker's batch holding its follow-up turn is written
- **THEN** the follow-up is stored as a child of that request, as with one worker

### Requirement: Poller worker observability

The service SHALL expose the poller's configured worker count, the number of its workers ingesting a blob at
that moment, and the time its workers wait for their turn to insert. An operator can then tell three states
apart: workers all busy, workers waiting for blobs, and workers held up by inserts.
The per-cycle poller metrics SHALL count each cycle's blobs and rows once, summed across its workers.

#### Scenario: Busy workers are visible

- **WHEN** `poll.workers` is `4` and three workers are ingesting a blob
- **THEN** the configured worker count reads `4` and the busy worker count reads `3`

#### Scenario: Insert waits are visible

- **WHEN** a worker's batch is due while another worker's insert is in flight
- **THEN** the time it waits before its own insert starts is recorded in the insert-wait metric

#### Scenario: Cycle counts sum the workers

- **WHEN** a cycle with `poll.workers` `2` ingests five blobs on one worker and four on the other
- **THEN** the blobs-ingested count for the cycle is incremented by nine

## MODIFIED Requirements

### Requirement: Batched inserts via a dedicated writer credential

The service SHALL insert rows into ClickHouse in batches, using a ClickHouse credential that is
separate from the read-only credential used by the query/discovery path. The read path's ClickHouse
access MUST remain read-only.

Within a single ingestion run (a poll cycle or a scheduled reconciliation run), the service SHALL
accumulate mapped rows across the run's blobs into shared batches and flush a batch when it reaches
**either** the configured row count (`sync.batch-size`) **or** a configured accumulated serialized-byte
size (`sync.max-batch-bytes`), whichever is reached first, and once more at the end of the run — rather
than flushing a separate partial batch per blob — so that a run of many small blobs produces few large
inserts rather than one insert per blob. A poll cycle with more than one worker (see "A poll cycle
ingests its blobs on a bounded number of workers") SHALL keep one set of batches per worker, shared
across the blobs that worker ingests, under the same bounds and flushed once more at the end of the
cycle; the bounds therefore apply to each worker's batch per target, and the rows the poller holds open
grow with its worker count. The byte-size bound SHALL ensure that accumulating rows across
a run's blobs cannot, on its own, grow a batch's in-memory serialized payload past the JVM's maximum
array length — the bound caps the multi-row buffer, not a single row, so a lone row whose own serialized
form exceeds the array length remains an inherent limit it cannot guard against. The accumulated-byte
estimate SHALL approximate each row's **escaped UTF-8** serialized size — accounting for JSON string
escaping and multi-byte characters — so that the bound reflects the payload actually produced at flush
rather than an undercount, while remaining a cheap estimate rather than a real serialization.

When the writer serializes a batch for insertion it MUST NOT first materialize the entire batch as a
single in-memory buffer (neither one `String` nor one `byte[]`); it SHALL stream the batch to ClickHouse
row by row, so the peak insert memory beyond the retained row buffer is bounded by roughly a single
row's serialized form regardless of batch size. The shipped default byte bound (`sync.max-batch-bytes`)
SHALL be heap-relative — small enough that a full batch flushes safely under a typical container heap —
while remaining operator-overridable within the validated range.

The isolation of a single blob's ingest failure (counted and skipped, the run continuing and the
watermark still advancing) SHALL be preserved, and such a failure MUST NOT discard rows already
accumulated from other blobs in the same run.

#### Scenario: Rows are inserted in batches

- **WHEN** a file yields more rows than the configured batch size
- **THEN** the service inserts the rows in multiple batches of at most the configured size

#### Scenario: A run's small blobs share batches

- **WHEN** an ingestion run processes many blobs that each yield fewer rows than the configured batch
  size
- **THEN** their rows accumulate into shared batches flushed when the configured size is reached and
  once at the end of the run, rather than one insert per blob

#### Scenario: Each poller worker batches the blobs it ingests

- **WHEN** a poll cycle with `poll.workers` `2` ingests six small blobs, three on each worker, and no batch
  reaches a bound during the cycle
- **THEN** each worker writes its three blobs' rows in one insert per target table at the end of the cycle, so
  the cycle issues at most two inserts per target table

#### Scenario: A large-row batch flushes on the byte bound before the row count

- **WHEN** the rows accumulated in the shared buffer reach the configured serialized-byte size before
  the buffer reaches the configured row count
- **THEN** the service flushes the buffered rows as a batch at that point, so the in-memory payload
  stays bounded regardless of individual row size

#### Scenario: A batch is streamed to ClickHouse without a whole-batch buffer

- **WHEN** the writer flushes a batch to ClickHouse
- **THEN** it serializes and sends the rows incrementally rather than first assembling the entire batch
  as one in-memory `byte[]` or `String`, so peak insert memory beyond the retained row buffer does not
  scale with the batch's total serialized size

#### Scenario: A failed blob does not discard the run's buffered rows

- **WHEN** one blob fails to ingest after earlier blobs in the same run have already contributed rows
  to the shared batch
- **THEN** the service counts and skips the failing blob and retains the rows already accumulated from
  the other blobs

#### Scenario: Writer credential is isolated from the read path

- **WHEN** the sync job writes to ClickHouse
- **THEN** it uses the dedicated writer credential, and the read/discovery path continues to use its
  own read-only credential
