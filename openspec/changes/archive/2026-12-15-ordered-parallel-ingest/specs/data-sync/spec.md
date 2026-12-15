# Spec Delta

## ADDED Requirements

### Requirement: Ingest spreads its CPU work over threads without changing what it writes

`sync.ingest-threads` (default `1`, between `1` and `32`) SHALL set how many threads ingest uses for work that
touches one blob or one row by itself. A value outside the range SHALL fail startup with an error naming the
property.

With more than one thread, the poller SHALL read, decompress, parse and map up to that many of a cycle's selected
blobs at a time, each blob on one thread. It SHALL still ingest the blobs into the cycle's one sink in their listed
order, and each blob's records in line order. The request-delta stage SHALL hash each row's history and rewrite each
row's body on the same threads. It SHALL choose each row's parent one row at a time, in request-time order.

What a cycle writes SHALL NOT depend on the setting: the same rows, with the same values apart from the
server-assigned `_ingested_at`, in the same order, through the same batch inserts. The same blobs SHALL be recorded in
the ingest ledger and the failure ledger. The memory a thread holds ahead of the sink SHALL be bounded by a few
chunks of records, whatever the size of a blob.

The poller SHALL record, per cycle, the time its ingesting thread waited for records not read yet, as the timer
`poll.read.wait`.

#### Scenario: One thread ingests as before

- **WHEN** `sync.ingest-threads` is `1`, or the property is absent, and a cycle selects three blobs
- **THEN** the poller reads and ingests them one after another on the cycle's thread

#### Scenario: Several threads write what one thread writes

- **WHEN** `sync.ingest-threads` is `4`, `sync.request-body-mode` is `delta`, and a cycle selects fourteen blobs of
  interleaved conversations whose batches fill part-way through blobs
- **THEN** the cycle issues the same batch inserts with the same rows, in the same order, as it does with one thread,
  and every follow-up turn links to the same parent

#### Scenario: A blob that fails part-way is abandoned as with one thread

- **WHEN** `sync.ingest-threads` is `4` and one of a cycle's blobs is cut off part-way through
- **THEN** that blob is counted, recorded in the failure ledger and skipped, the records read before the cut are not
  written with the next batch, the blobs listed after it are ingested, and the watermark advances

#### Scenario: A failed write stops the read-ahead

- **WHEN** `sync.ingest-threads` is `4` and a batch insert fails because ClickHouse is unavailable
- **THEN** the cycle fails, the threads still reading stop, the watermark holds, and the blobs whose rows were not all
  written are not recorded in the ingest ledger

#### Scenario: A follow-up in the same flush links as with one thread

- **WHEN** `sync.ingest-threads` is `4`, `sync.request-body-mode` is `delta`, and one payload flush holds a request and
  its follow-up turn
- **THEN** the follow-up's `request_parent_hash` is the request's path, as with one thread

#### Scenario: An out-of-range thread count fails startup

- **WHEN** `sync.ingest-threads` is `0` or `33`
- **THEN** the service fails to start, and the error names `sync.ingest-threads`

#### Scenario: Waiting for reads is observable

- **WHEN** a cycle with `sync.ingest-threads` set to `4` ingests several blobs
- **THEN** `poll.read.wait` records the time the cycle's ingesting thread spent waiting for records, beside
  `poll.duration`
