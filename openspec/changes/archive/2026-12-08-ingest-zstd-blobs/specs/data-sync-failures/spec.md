## MODIFIED Requirements

### Requirement: Failures are classified as transient or deterministic

Every recorded failure SHALL carry one class, `transient` or `deterministic`, and one stable reason code.

The service SHALL classify a failure as `deterministic` only when repeating the attempt cannot succeed with
the same blob and the same configuration:

| Reason code          | Failure |
|----------------------|---------|
| `corrupt_gzip`       | The blob starts with the gzip magic and its gzip stream is invalid: a bad header, a bad CRC or an invalid deflate block. |
| `corrupt_zstd`       | The blob starts with the zstd magic and its zstd stream is invalid: a bad frame header, an invalid block (a block size over the 128 KiB the format allows included) or a bad content checksum. |
| `unsupported_format` | No decoder can read the blob: its leading bytes are neither the gzip magic `1F 8B` nor the zstd magic `28 B5 2F FD`, or it is zstd with a frame window over 8 MiB (for a single-segment frame, a content size over 8 MiB). |
| `mapping_error`      | Mapping a record, or a deriver or transform applied to it, raised an error. |
| `blob_missing`       | The blob is no longer listed by the store, so it was deleted or has expired. |
| `rejected_by_server` | ClickHouse refused the blob's rows with a data-class error, isolated by splitting the batch. |
| `skipped_records`    | The blob was ingested, but some of its lines were skipped or records dropped. It applies only to `records` subjects. |

Every other failure SHALL be `transient`. In particular, a gzip or zstd stream that ends early (an end-of-input
`EOF`) SHALL be `transient`, because a read that was cut short cannot be told apart from a truncated blob. For the
same reason, a blob that ends before its leading bytes decide its format, an empty blob included, SHALL be
`transient`, and so SHALL a zstd blob that ends one to three bytes into its next frame's magic. A damaged zstd size
field that claims more bytes than the blob still holds, within the format's limits, looks the same as a cut-off read
and is `transient` too: it is retried until `sync.retry.max-attempts` and then parked as `read_error`. A blob cut
exactly at a gzip member or zstd frame boundary cannot be detected and is ingested with the members or frames before
the cut. The transient reason codes are:

| Reason code      | Failure |
|------------------|---------|
| `read_error`     | Opening or reading a blob failed, or another blob-level failure occurred. |
| `listing_failed` | Listing a day's prefix failed. |
| `prepare_failed` | Preparing a day failed: resolving its prefix, or reading the catalog for its write path. |
| `write_failed`   | During the blob loop, a batch insert that was not split by blob, a read or write of the ingest ledger, or a failure-event write failed. |
| `storage_full`   | ClickHouse refused a write for lack of disk space. |

The last four apply only to days. A failed retry of a `records` subject is classified as a blob's would be.

#### Scenario: A mapping fault is deterministic

- **WHEN** a deriver raises an error while a record of a blob is mapped
- **THEN** the blob's failure is recorded with the class `deterministic` and the reason `mapping_error`

#### Scenario: A refused blob is deterministic

- **WHEN** a batch split isolates a blob whose rows ClickHouse still refuses with `TYPE_MISMATCH`
- **THEN** the blob's failure is recorded with the class `deterministic`, the reason `rejected_by_server`, and a
  message naming the target table and `53 TYPE_MISMATCH`

#### Scenario: An early end of the gzip stream is transient

- **WHEN** reading a blob ends with an unexpected end of the gzip input
- **THEN** the failure is recorded with the class `transient` and the reason `read_error`

#### Scenario: A corrupt zstd stream is deterministic

- **WHEN** a blob starts with the zstd magic and one of its blocks cannot be decoded
- **THEN** the blob's failure is recorded with the class `deterministic` and the reason `corrupt_zstd`

#### Scenario: An early end of the zstd stream is transient

- **WHEN** reading a zstd blob ends before its last frame is complete
- **THEN** the failure is recorded with the class `transient` and the reason `read_error`

#### Scenario: A zstd block over the format's limit is corrupt, not an early end

- **WHEN** a zstd block header claims a block of 128 KiB plus one byte, and fewer bytes follow
- **THEN** the blob's failure is recorded with the class `deterministic` and the reason `corrupt_zstd`

#### Scenario: A zstd blob cut inside its next frame's magic is transient

- **WHEN** a zstd blob holds one complete frame followed by the first one to three bytes of a frame magic
- **THEN** the failure is recorded with the class `transient` and the reason `read_error`, and the blob is not
  recorded as ingested

#### Scenario: A blob in neither format is unsupported, not corrupt

- **WHEN** a blob's leading bytes are neither `1F 8B` nor `28 B5 2F FD`
- **THEN** the blob's failure is recorded with the class `deterministic` and the reason `unsupported_format`, not
  `corrupt_gzip`

#### Scenario: A valid zstd frame the decoder cannot read is unsupported, not corrupt

- **WHEN** a zstd blob's frame header declares a window over 8 MiB and its blocks are otherwise valid
- **THEN** the blob's failure is recorded with the class `deterministic` and the reason `unsupported_format`, not
  `corrupt_zstd`

#### Scenario: The stream-format reason codes are filterable

- **WHEN** the caller requests `GET /v1/data-sync/failures?state=parked&reason=corrupt_zstd`, or
  `POST /v1/data-sync/failures/retry` with `{"state": "parked", "reason": "unsupported_format"}`
- **THEN** the request is accepted, and it lists or requeues only parked subjects whose latest failure reason is
  that code

#### Scenario: Disk exhaustion fails a day transiently

- **WHEN** a reconciliation day fails because ClickHouse refused a batch insert for lack of disk space
- **THEN** the day's failure is recorded with the class `transient` and the reason `storage_full`
