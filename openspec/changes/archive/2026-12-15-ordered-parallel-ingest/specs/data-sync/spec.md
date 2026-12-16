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
the ingest ledger and the failure ledger, with one exception below: a read ahead whose download failed after it
waited may succeed when the blob is opened again.

`sync.ingest-read-ahead-bytes` (default `64MB`, between `8MB` and `1GB`) SHALL bound, per reading thread and whatever
the size of a blob, the records held ahead of the ingesting thread to about that many bytes of decompressed lines:
rounded down to whole chunks of about 4 MiB, each of which may run over by one record. The mapped rows held are of
the order of those bytes, so the memory read-ahead adds is about `sync.ingest-threads` times the budget. A thread that
holds its budget SHALL wait until the ingesting thread takes some of it, and one whose blob fits the budget SHALL read
that blob to its end. A value outside the range, or an empty one, SHALL fail startup with an error naming the
property.

A reading thread that ends without handing over how its read ended SHALL fail its blob, or the cycle for an error,
as the same failure would on one thread; the cycle SHALL NOT wait for it. A read that waited for room holds its
download open until the ingesting thread catches up. When such a read then fails with an I/O error, the thread SHALL
open the blob again and hand over only the records after the last one it took, up to three times and only while each
open gets further than the one before. A read that fails without having waited, or without getting further, or on a
corrupt or unreadable stream, SHALL fail its blob as on one thread. A thread cancelled because its cycle stopped
SHALL stop at its next hand-over.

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

#### Scenario: A reading thread stops at its read-ahead budget

- **WHEN** `sync.ingest-read-ahead-bytes` is `12MB` and a blob read ahead holds twenty records of about 1 MiB each,
  none of them ingested yet
- **THEN** its reading thread stops after about 12 MiB of records and waits

#### Scenario: A blob that fits the budget is read to its end

- **WHEN** `sync.ingest-read-ahead-bytes` is `32MB` and a blob read ahead holds twenty records of about 1 MiB each,
  none of them ingested yet
- **THEN** its reading thread reads all twenty records

#### Scenario: A download dropped while its read waited is resumed

- **WHEN** `sync.ingest-threads` is `2`, a blob's read ahead waits for room after twelve records, and its download then
  fails on record sixteen
- **THEN** the thread opens the blob again and hands over records sixteen to the last, the cycle writes what one
  thread writes, the blob reports the same skipped lines, and no blob fails

#### Scenario: A read that fails before it waited fails its blob

- **WHEN** `sync.ingest-threads` is `2` and a blob's read ahead fails on record three, before it waited for room
- **THEN** the blob is opened once and fails, as with one thread

#### Scenario: A blob that fails at the same place again fails after one extra open

- **WHEN** `sync.ingest-threads` is `2`, a blob's read ahead waits for room after twelve records, and every open of it
  fails on record sixteen
- **THEN** the blob is opened twice and fails

#### Scenario: A cancelled reading thread stops at its next hand-over

- **WHEN** a cycle stops while a reading thread has room left in its read-ahead budget
- **THEN** the thread stops at its next hand-over of records instead of reading its blob to the end

#### Scenario: A reading thread that ends without its end fails the blob

- **WHEN** `sync.ingest-threads` is `2` and a reading thread ends by an exception it does not hand over
- **THEN** the ingesting thread fails that blob within seconds instead of waiting for it

#### Scenario: An out-of-range read-ahead fails startup

- **WHEN** `sync.ingest-read-ahead-bytes` is `4MB`, `2GB` or empty
- **THEN** the service fails to start, and the error names `sync.ingest-read-ahead-bytes`

#### Scenario: An out-of-range thread count fails startup

- **WHEN** `sync.ingest-threads` is `0` or `33`
- **THEN** the service fails to start, and the error names `sync.ingest-threads`

#### Scenario: Waiting for reads is observable

- **WHEN** a cycle with `sync.ingest-threads` set to `4` ingests several blobs
- **THEN** `poll.read.wait` records the time the cycle's ingesting thread spent waiting for records, beside
  `poll.duration`
