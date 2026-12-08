## Why

The log shipper that writes DIAL usage logs to blob storage spends most of its CPU compressing them with gzip.
Compressing them with zstd costs several times less CPU and makes smaller blobs. ADAS reads only gzip, so a blob
written as zstd today fails to ingest and is parked as `corrupt_gzip`. The shipper can switch only after a
release of ADAS that reads both formats is deployed.

## What Changes

- Data sync reads a blob compressed with either gzip or zstd. It picks the decoder from the blob's leading bytes
  (gzip `1F 8B`, zstd `28 B5 2F FD`), not from its name. gzip and zstd blobs can therefore sit under one prefix,
  and a day can be ingested while the shipper changes format. This applies to every ingest path: the poller, the
  scheduled reconciliation, the backfill and the retry sweep.
- Two new deterministic reason codes in the failure ledger:
  - `corrupt_zstd`: a zstd stream is invalid.
  - `unsupported_format`: the leading bytes match neither format, or a zstd frame declares a window over 8 MiB,
    which the decoder does not read (the default zstd level uses 2 MiB).

  `corrupt_gzip` keeps its meaning for a gzip stream with a bad header, CRC or deflate block. The `reason` filter
  of `GET /v1/data-sync/failures` and of the retry endpoint accepts the two new codes.
- **BREAKING** (failure-ledger reason code): a blob whose leading bytes are not a gzip header is now recorded as
  `unsupported_format`. Until now it was recorded as `corrupt_gzip`. Ledger entries already recorded keep their
  code. An operator who requeues by `reason=corrupt_gzip` needs to know about the new code.
- An early end of a zstd stream is `transient` (`read_error`), the same as an early end of a gzip stream. So is a
  blob that ends before its format can be decided, which is how an empty blob behaves today.
- A new counter, `sync.blobs.format`, counts the blobs whose format was decided, tagged `format` (`gzip`, `zstd`,
  `unsupported`). Operators can use it to watch a shipper switch.
- New runtime dependency: a pure-Java zstd decoder.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `data-sync`: a blob may be gzip or zstd, and its format is detected from its leading bytes. Covered by a new
  requirement, by "Log parsing and transformation" (the gzip-only wording), by "Scheduled daily ingestion" (which
  blob faults are isolated) and by the `sync.blobs.format` counter.
- `data-sync-failures`: "Failures are classified as transient or deterministic" gains `corrupt_zstd` and
  `unsupported_format`, narrows `corrupt_gzip` to gzip streams, and treats an early end of a zstd stream as
  transient.
- `data-sync-backfill`: the per-blob isolation wording in "Per-day failure isolation" moves from "gzip stream" to
  the compressed stream in either format.

## Impact

- **Code:**
  - `sync/LogParser` detects the format and picks the decoder.
  - `service/IngestFailureReason` and `service/IngestFailureClassifier` gain the new codes and their
    classification.
  - `blob/BlobClient` Javadoc is updated.
  - `sync/ZstdBlobInputStream` wraps the pure-Java decoder and sorts its faults into the typed exceptions.
  - Tests are added in `LogParserTest`, `DataSyncServiceTest`, `BlobPollingServiceTest`, the classifier test and the
    failure-ledger controller test.
- **API:** `/v1/data-sync/failures` can report and filter the two new `reason` values. Requests and responses
  keep their shape. The OpenAPI example stays valid.
- **Storage:** the ledger's `reason` column is `LowCardinality(String)`, so no migration is needed.
- **Dependencies:** a new pure-Java zstd decoder in `build.gradle`. The choice is explained in `design.md`.
- **Configuration:** no new property. `sync.max-line-bytes` still caps the decompressed line, in either format.
- **Docs:** `docs/architecture.md` describes blobs as "gzip or zstd". The upgrade guide of the release that ships
  this tells operators to deploy ADAS before switching the shipper, and lists the new reason codes.
- **Rollout:** ADAS first, then the shipper. A release of ADAS older than this one parks every zstd blob, so ADAS
  must not be rolled back past this release while zstd blobs remain unread.
