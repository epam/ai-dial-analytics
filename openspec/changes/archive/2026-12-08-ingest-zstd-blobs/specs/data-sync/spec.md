## ADDED Requirements

### Requirement: Blob compression format is detected from the leading bytes

The service SHALL accept a usage-log blob compressed with either gzip or zstd. It SHALL pick the decoder from the
blob's leading bytes, never from its name:

| Leading bytes  | Format |
|----------------|--------|
| `1F 8B`        | gzip   |
| `28 B5 2F FD`  | zstd   |

Blobs of both formats MAY be listed under one prefix, including within one day. Each SHALL be decoded by its own
leading bytes. Every ingest path SHALL apply the same detection: the poller, the scheduled reconciliation run,
the operator backfill and the retry sweep.

A gzip blob MAY hold several concatenated gzip members, and a zstd blob several concatenated zstd frames. The
service SHALL read each as one continuous stream.

Each blob's format SHALL be decided before any of its lines is parsed:

- A blob whose leading bytes match neither format SHALL fail without any of its records being mapped, and SHALL be
  recorded in the failure ledger with the reason `unsupported_format` (see `data-sync-failures`). Its day continues
  with the remaining blobs.
- A blob that ends before its leading bytes decide its format, an empty blob included, SHALL fail with the
  transient reason `read_error`. It cannot be told apart from a read that was cut short.

The service SHALL read a zstd frame whose window is at most 8 MiB, the size the zstd format recommends every decoder
support. A frame whose window is larger SHALL fail the blob with the deterministic reason `unsupported_format`, not
`corrupt_zstd`: the stream is valid, but the service cannot read it. A frame whose content size is known up front (a
single-segment frame) declares no window, and its whole content is its window: one whose content size is over 8 MiB
SHALL fail the same way. The service SHALL check each frame's header before decoding any of its blocks, so a refused
frame never has its content buffered. zstd levels 1 to 19 without long-distance matching stay within 8 MiB; levels 20
and above, and long-distance matching, may not.

`sync.max-line-bytes` SHALL bound each decompressed line in either format alike.

The service SHALL expose a counter, `sync.blobs.format`, tagged `format` with `gzip`, `zstd` or `unsupported`. It
SHALL be incremented once for each blob read whose format was decided, on every ingest path. A zstd blob's format is
decided by its first frame header: when that frame's window is over 8 MiB, the blob SHALL be counted as
`unsupported`, not `zstd`. A blob that ended before its format was decided SHALL NOT be counted.

#### Scenario: A zstd blob is ingested

- **WHEN** a blob named `logs/a.log.zst` starts with `28 B5 2F FD` and holds three valid NDJSON records
- **THEN** its three records are mapped and written, the blob is recorded in the ingest ledger, and
  `sync.blobs.format{format=zstd}` grows by one

#### Scenario: A gzip blob is ingested as before

- **WHEN** a blob named `logs/b.log.gz` starts with `1F 8B` and holds valid NDJSON records
- **THEN** its records are mapped and written as before, and `sync.blobs.format{format=gzip}` grows by one

#### Scenario: Both formats are ingested from one prefix

- **WHEN** a day's prefix lists one gzip blob and one zstd blob
- **THEN** both are ingested in the same run, each decoded by its own leading bytes

#### Scenario: The format follows the bytes, not the name

- **WHEN** a blob named `logs/c.log.gz` starts with the zstd magic
- **THEN** it is decoded as zstd and ingested

#### Scenario: Concatenated gzip members are read as one stream

- **WHEN** a gzip blob holds two gzip members written one after the other, each with records
- **THEN** the records of both members are ingested

#### Scenario: Concatenated zstd frames are read as one stream

- **WHEN** a zstd blob holds two zstd frames written one after the other, each with records
- **THEN** the records of both frames are ingested, and line numbers continue across the frame boundary

#### Scenario: A blob in neither format is parked

- **WHEN** a blob starts with `{"` because it holds uncompressed NDJSON
- **THEN** none of its records is written, the blob's failure is recorded with the class `deterministic` and the
  reason `unsupported_format`, `sync.blobs.format{format=unsupported}` grows by one, and the day's other blobs are
  ingested

#### Scenario: A zstd window over 8 MiB is unsupported

- **WHEN** a zstd blob was streamed with long-distance matching, so its frame header declares a 16 MiB window
- **THEN** none of its records is written, the blob's failure is recorded with the class `deterministic` and the
  reason `unsupported_format`, and `sync.blobs.format{format=unsupported}` grows by one, not `format=zstd`

#### Scenario: A single-segment zstd frame over 8 MiB is unsupported

- **WHEN** a zstd blob's first frame is single-segment, declaring no window and a content size of 8 MiB plus one byte
- **THEN** none of its records is written, its content is not buffered, and the blob's failure is recorded with the
  class `deterministic` and the reason `unsupported_format`

#### Scenario: A zstd window of exactly 8 MiB is read

- **WHEN** a zstd blob's frame header declares an 8 MiB window
- **THEN** its records are ingested

#### Scenario: A short blob agreeing with neither magic is unsupported, not an early end

- **WHEN** a blob holds only the two bytes `1F 00`
- **THEN** its failure is recorded with the class `deterministic` and the reason `unsupported_format`, not the
  transient `read_error`: its leading bytes already rule out both formats

#### Scenario: An empty blob is a transient read failure

- **WHEN** a listed blob has zero bytes
- **THEN** its failure is recorded with the class `transient` and the reason `read_error`, and
  `sync.blobs.format` does not change

#### Scenario: The line cap applies to zstd lines

- **WHEN** a zstd blob holds a line whose decompressed length exceeds `sync.max-line-bytes`
- **THEN** that line is skipped and counted on `sync.lines.oversized`, and the lines after it are parsed

## MODIFIED Requirements

### Requirement: Scheduled daily ingestion

The service SHALL run a data-sync job automatically on a daily schedule driven by a configurable
cron expression. This scheduled run serves as a **reconciliation safety net** that complements the
near-real-time polling path: it lists the target prefix once a day, ingests the blobs the ingest ledger
does not record — those the poller missed (e.g. during downtime longer than the poller's restart lookback
window, or finalization beyond the poller's band) — and skips, and counts, the blobs it does record. It
records each blob it ingests as soon as that blob's rows are written. The job MUST run in-process and MUST
NOT be triggerable via an HTTP endpoint in this phase. The scheduler MUST be configured such that a new run
cannot start while a previous run is still in progress.

A failure to ingest a single blob SHALL NOT abort the run. Such failures include:
- the blob cannot be opened or read;
- its compressed stream is invalid, or it is compressed in neither gzip nor zstd;
- mapping one of its records raises an error.

The run SHALL record the blob's failure in the failure ledger (see `data-sync-failures`), count it, and continue
with the day's remaining blobs. Rows that the failing blob still had buffered SHALL be discarded, unwritten.
Rows of it that an earlier batch already wrote, because a batch filled while the blob was read, stay written: the
blob is not recorded in the ingest ledger, and they are collapsed only if the blob is ingested again. A blob whose
failure is deterministic is parked rather than retried, so until an operator requeues it those rows stay as written.

The run SHALL fail its day only on a day-level fault:
- listing the prefix fails;
- preparing the day fails;
- a batch insert or ingest-ledger write fails;
- writing a blob's failure event fails.

The run's outcome SHALL be reported as a failure when the day failed or when any of its blobs failed. A day
that failed SHALL be recorded in the failure ledger. A later scheduled run does not retry it, since that run
targets its own day. Instead the retry sweep retries the failed day, and an operator backfill can also recover
it; either way only the blobs the failed run did not finish are ingested.

#### Scenario: Job runs on schedule

- **WHEN** the configured cron time is reached and no sync is currently running
- **THEN** the service starts a reconciliation sync run without any external trigger

#### Scenario: Overlapping runs are prevented

- **WHEN** the cron time is reached while a previous sync run is still in progress
- **THEN** the service does not start a second concurrent run

#### Scenario: Reconciliation skips what the poller already ingested

- **WHEN** the daily run lists the target prefix and the ledger records some of its blobs
- **THEN** the run does not read or insert those blobs, counts them as skipped, and ingests only the
  remaining blobs

#### Scenario: Reconciliation re-ingests what the poller missed

- **WHEN** the daily run lists a blob the ledger does not record, for example one finalized beyond the
  poller's band or written while the service was down
- **THEN** the run ingests it and records it, so no blob is lost to a poller gap

#### Scenario: A failed run keeps what it wrote

- **WHEN** a reconciliation run fails after some of its writes succeeded
- **THEN** the blobs whose rows were all written are recorded and the rest are not

#### Scenario: A bad blob does not stop the day

- **WHEN** the third of five blobs under the day's prefix has a corrupt gzip or zstd stream
- **THEN** the run records that blob's failure, ingests and records the other four blobs, reports its outcome
  as a failure, and does not record a day failure

#### Scenario: A failed day is recorded for retry

- **WHEN** the run cannot list the day's prefix because the store is unreachable
- **THEN** the day fails and is recorded in the failure ledger as a pending day failure, which the retry sweep
  attempts once its backoff has elapsed

### Requirement: Log parsing and transformation

The service SHALL read each blob as a newline-delimited JSON (NDJSON) stream compressed with gzip or zstd
(see "Blob compression format is detected from the leading bytes") and transform each record into a ClickHouse
row according to an external column mapping (see "Configurable column mapping").
For each declared **mapped** column the service SHALL resolve the configured source —
a dotted JSON path within the record, or the `$sourceFile` synthetic token — coerce the resolved value
to the column's declared extraction kind, apply the configured transform (if any), and resolve absent
or blank source values as follows: if the column declares a default, the service SHALL use that
default; otherwise, if the column is declared `nullable`, the service SHALL emit a JSON `null` for that
column; otherwise the service SHALL fall back to the kind's zero value (so a non-nullable column
without a producer value still inserts safely). For a declared **derived** column the service SHALL
instead resolve each path in the column's `sources` list to a node and compute the value via the named
deriver (see "Closed named deriver registry"), then apply the same absent/blank fallback. The merged
streaming `assembled_response` field MAY be read as a deriver source (e.g. for `response_id` and
body-derived token counts) and MAY additionally be persisted as a column of its own (see "The merged
assembled response is persisted"); the two uses are independent. Columns whose source is a JSON
array SHALL be mapped using the `string-array` transform with the `array<string>` kind. The transform
that converts an ISO-like timestamp to a ClickHouse `DateTime64` literal (replacing `T` with a space)
SHALL be available as a named transform. Monetary columns (`total_price`, `deployment_price`) SHALL be
coerced so the producer's decimal value is preserved exactly (passed through without lossy binary
floating-point conversion). `response.status` SHALL be mapped with the numeric (long) kind so it is
stored as an integer.

#### Scenario: NDJSON record is mapped via the configured mapping

- **WHEN** a blob contains a valid NDJSON usage-log record
- **THEN** the service produces a row whose keys are exactly the configured column names, each value
  resolved from its configured source path (or computed by its configured deriver), coerced to its
  declared kind, and passed through its configured transform

#### Scenario: Derived column is computed at ingest

- **WHEN** a declared column specifies a `derive` name with `sources` instead of a single `source`
- **THEN** the service computes its value with the named deriver from the resolved source nodes and
  applies the column's absent/blank fallback

#### Scenario: Response status is stored as a number

- **WHEN** a record's `response.status` is mapped with the numeric kind
- **THEN** the inserted value is the status as an integer suitable for a `UInt16` column

#### Scenario: Absent value in a nullable column becomes null

- **WHEN** a declared column is nullable, has no configured default, and its source value is absent or
  blank in the record
- **THEN** the row emits a JSON `null` for that column rather than a zero or empty value

#### Scenario: Absent value in a non-nullable column without a default falls back to zero

- **WHEN** a declared column is not nullable, has no configured default, and its source value is absent
  or blank
- **THEN** the row uses the extraction kind's zero value so the insert remains valid

#### Scenario: Missing source falls back to the configured default

- **WHEN** a declared column's source value is absent or blank in the record and the column declares a
  default
- **THEN** the row uses the configured default for that column

#### Scenario: Monetary value is preserved exactly

- **WHEN** a record carries a `token_usage.price` or `token_usage.deployment_price` decimal value
- **THEN** the inserted value preserves the producer's decimal precision without binary
  floating-point rounding
