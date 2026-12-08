## 1. Dependency

- [x] 1.1 Add `io.airlift:aircompressor-v3` to `build.gradle` with a short comment saying why it is the pure-Java
      decoder: the native ones link against glibc, and the runtime image is Alpine
- [x] 1.2 Confirm the runtime classpath gains no transitive dependencies (`./gradlew dependencies --configuration runtimeClasspath`)

## 2. Format detection and decoding

- [x] 2.1 In `sync/LogParser`, read up to four leading bytes through a `PushbackInputStream` and select gzip
      (`1F 8B`) or zstd (`28 B5 2F FD`). End of input before a decision raises `EOFException`. Any other prefix raises
      a new `UnsupportedBlobFormatException` (an `IOException`). Rename `rawGzipStream` and update the Javadoc to say
      "gzip or zstd"
- [x] 2.2 Decode zstd with `ZstdJavaInputStream` by name, never the auto-selecting `ZstdInputStream`. Wrap the
      decoder's malformed-input error in a new `CorruptZstdException` (an `IOException`), and rethrow a truncated
      stream as `EOFException`
- [x] 2.3 Register the `sync.blobs.format` counter, tagged `format` with `gzip`, `zstd` and `unsupported`, in
      `LogParser`, and increment it once per blob whose format was decided
- [x] 2.4 `LogParserTest`: a zstd blob is parsed record for record like the same content in gzip. A gzip-named
      blob holding zstd bytes is decoded as zstd. Two concatenated zstd frames are read as one stream, and line
      numbers continue across them
- [x] 2.5 `LogParserTest`: an empty blob, a one-byte blob, and a blob cut off mid-frame each raise `EOFException`.
      A damaged zstd block raises `CorruptZstdException`. A `{"`-prefixed blob raises
      `UnsupportedBlobFormatException`. Pin how the decoder reports each case, and settle the design's open question
- [x] 2.6 `LogParserTest`: a zstd line longer than `sync.max-line-bytes` is skipped and counted on
      `sync.lines.oversized`
- [x] 2.9 `LogParserTest`: reference-encoded fixtures (`zstd` CLI) in `fixtures/zstd/`: three concatenated frames
      (streamed, empty, single-segment without checksum) read back in order, and a streamed `--long=24` frame (16 MiB
      window) is `unsupported_format`, not `corrupt_zstd`
- [x] 2.10 `ZstdBlobInputStream` checks each frame header before decoding: a declared window or single-segment
      content size over 8 MiB is `UnsupportedBlobFormatException` and counts as `format=unsupported`, a block size over
      128 KiB is `CorruptZstdException`, and a cut inside the next frame's magic is `EOFException`. `LogParserTest`
      pins each, plus an exact 8 MiB window that is read and a window log of 31
- [x] 2.7 Time the zstd and gzip decoding of the same generated NDJSON in a local, non-CI micro-check, and report
      the relative result in the apply summary, not in a tracked file
- [x] 2.8 Update the `blob/BlobClient.openStream` Javadoc ("still compressed, gzip or zstd")

## 3. Failure classification

- [x] 3.1 Add `CORRUPT_ZSTD(true)` and `UNSUPPORTED_FORMAT(true)` to `IngestFailureReason`
- [x] 3.2 In `IngestFailureClassifier.classifyBlob`, map `UnsupportedBlobFormatException` to `UNSUPPORTED_FORMAT`
      and `CorruptZstdException` to `CORRUPT_ZSTD`, after the mapping check and alongside `ZipException`. Update the
      class Javadoc
- [x] 3.3 `IngestFailureClassifierTest`: one case per new code, a zstd `EOFException` staying `READ_ERROR`, and a
      headerless blob no longer giving `CORRUPT_GZIP`
- [x] 3.4 `DataSyncFailuresControllerTest`: `reason=corrupt_zstd` and `reason=unsupported_format` are accepted by
      the list and retry filters

## 4. End-to-end ingest

- [x] 4.1 `DataSyncServiceTest` (reconciliation, through `BlobIngestor` and the failure service): a gzip blob and a
      zstd blob under one prefix are both ingested and recorded in the ingest ledger
- [x] 4.2 The same test: a damaged zstd blob and a plain-text blob are recorded as `corrupt_zstd` and
      `unsupported_format`, and the day's other blobs are ingested. `corruptBlobDoesNotStopItsDay` now writes a real
      corrupt gzip blob (gzip magic, unknown method) and still expects `corrupt_gzip`
- [x] 4.3 `BlobPollingServiceTest`: the poller's plain-text blob is now recorded as `unsupported_format`, which pins
      the BREAKING change on the poller path

## 5. Specs and docs

- [x] 5.1 Check the delta specs against the shipped behaviour: the reason codes, the transient and deterministic
      split, the counter name and tags, and the scenario order the tests pin
- [x] 5.2 At archive, also reword the `data-sync` Purpose ("parses each gzip or zstd NDJSON file"), which the
      delta does not cover
- [x] 5.3 `docs/architecture.md`: blob storage holds DIAL usage logs "as gzip or zstd NDJSON files"
- [x] 5.4 In the upgrade guide of the release that ships this (`docs/release-0.25-upgrade.md`, new; created as it was
      missing), say that ADAS goes before the shipper switch, list the two new reason codes, note that a headerless
      blob is now `unsupported_format`, and give the rollback order
- [x] 5.5 Regenerate `docs/openapi.json` if the `reason` schema text changes (it does not: reasons appear only as
      examples), and confirm the OpenAPI document test still passes
- [x] 5.6 No `docs/configuration.md` change: the change adds no property

## 6. Verification

- [x] 6.1 Run `.claude/skills/pr-ready/hygiene-sweep.pl` on the branch, with no environment names or measured
      figures in code, tests, specs or docs
- [x] 6.2 `./gradlew clean build` passes
