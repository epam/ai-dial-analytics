## Context

Every ingest path reads blobs through `LogParser.parse`, which wraps the raw stream in a `GZIPInputStream`. The
paths are the poller, the scheduled reconciliation, the backfill and the retry sweep. `BlobIngestor` is the only
caller.

When ingest fails, `IngestFailureClassifier` sorts the failure by its cause chain:

- a `ZipException` becomes `corrupt_gzip`, which is deterministic and parks the blob;
- an `EOFException` falls through to `read_error`, which is transient;
- a `RecordMappingException` becomes `mapping_error`.

Blob discovery lists by prefix and has no filter on the file extension. A shipper that writes `*.log.zst` beside
`*.log.gz` therefore needs no change to listing. Only decoding and classification change.

The runtime image is `eclipse-temurin:25-jre-alpine`, which uses musl libc. The entrypoint and the Gradle test tasks
already run with `--sun-misc-unsafe-memory-access=allow` and `--enable-native-access=ALL-UNNAMED`, because Arrow
needs them. No zstd library is on the runtime classpath today. `commons-compress` is there, but its zstd streams
delegate to `zstd-jni`, which is not present.

## Goals / Non-Goals

**Goals:**

- Ingest gzip and zstd blobs side by side, with no configuration, so the log shipper can switch formats at any
  time after this release is deployed.
- Classify each failure with a reason code that names the real fault.
- Make a shipper switch visible on a metric.

**Non-Goals:**

- Writing zstd anywhere. ADAS only reads blobs.
- Other formats: uncompressed NDJSON, lz4, snappy, bzip2. These are recorded as `unsupported_format`.
- zstd dictionaries and skippable frames. A frame that needs a dictionary fails as `corrupt_zstd`. A blob that
  starts with a skippable frame is `unsupported_format`. The log shipper writes neither.
- zstd windows over 8 MiB. See "A window over 8 MiB is `unsupported_format`" below.
- Faster ingest. Profiling the parse and mapping path, and ClickHouse body codecs, are separate work.

## Decisions

### Detect the format from the magic bytes, not the name or a property

`LogParser` reads up to four leading bytes through a `PushbackInputStream`, pushes them back, and picks the
decoder. Every valid blob of either format is longer than four bytes, so the read never blocks a decision:

- `1F 8B` selects gzip;
- `28 B5 2F FD` selects zstd;
- anything else fails with `UnsupportedBlobFormatException`, an `IOException`;
- fewer than four bytes that agree with a magic as far as they go (an empty blob included) raise `EOFException`,
  so the outcome is the same as today's empty blob.

- *Rejected: decide by file extension.* The extension is a naming convention of the shipper, not a property of the
  bytes. It would break with a renamed blob or a changed file-name template, and with keys that carry no extension
  at all.
- *Rejected: a `sync.blob-compression` property.* A switch happens while blobs of the old format are still
  unread, and retries and backfills reach back weeks. A single setting cannot cover both formats under one prefix,
  and a wrong value would park every blob.

### Pure-Java zstd decoder: `io.airlift:aircompressor-v3`, using `ZstdJavaInputStream` explicitly

- *Rejected: `com.github.luben:zstd-jni`.* Its bundled Linux libraries link against glibc (`libc.so.6`,
  `GLIBC_2.x` symbol versions) and would fail to load on the Alpine image unless `gcompat` were installed. It is
  also a native dependency for every architecture the image is built for. `commons-compress`'s zstd streams use it
  underneath, so they are rejected for the same reason.
- *Rejected: aircompressor's auto-selecting `ZstdInputStream`.* It may try the bundled native `libzstd`, which is
  also linked against glibc. Naming `ZstdJavaInputStream` keeps the decoder pure Java and the same on every
  platform.
- *Trade-off:* a Java decoder is slower than native zstd. Decompression is a small part of ingest CPU next to
  JSON parsing, mapping and inserts. A local timing against gzip on the same generated data checks this, and
  the choice is revisited only if that timing or later profiling says so. The library has no runtime dependencies
  and needs Java 22 or newer, which the project's Java 25 meets.

### Typed exceptions carry the classification

`LogParser` turns decoder faults into exceptions the classifier can match without knowing the library:

- `UnsupportedBlobFormatException` maps to `unsupported_format`.
- `CorruptZstdException`, an `IOException`, wraps the decoder's malformed-input error and maps to `corrupt_zstd`.
- A truncated zstd stream is rethrown as `EOFException`, so it stays `read_error` like a truncated gzip stream. The
  decoder reports truncation only as a plain `IOException` ("Not enough input bytes"), so the wrapper tells it apart by
  whether the blob read has already ended, not by the message. A fault of the blob read itself propagates unchanged.
- An invalid frame header surfaces as an `IllegalStateException` and a damaged block or checksum as the library's
  `MalformedInputException`, so any other runtime fault of the decoder counts as `corrupt_zstd`.
- A frame whose window is over 8 MiB is refused before the decoder sees it, as an `UnsupportedBlobFormatException`,
  described in the next section.
- `ZipException` still maps to `corrupt_gzip`.

The classifier checks them in this order: mapping first, then format, then corruption, so a mapping fault is never
hidden behind a stream error. The data-sync and data-sync-failures specs describe the codes. The ledger's
`reason` column is `LowCardinality(String)`, and the list and retry endpoints build their accepted values from the
enum, so adding enum constants needs no migration and no endpoint change.

- *Rejected: reuse `corrupt_gzip` for zstd.* The name would mislead operators who filter by it.
- *Rejected: one generic `corrupt_stream`.* It would replace a code operators already filter on and still not
  tell "wrong format" from "damaged data".

### A window over 8 MiB is `unsupported_format`

The decoder reads a compressed block only when its frame's declared window is at most 8 MiB (`MAX_WINDOW_SIZE`, "not
yet supported" above it). That is the window size the zstd format recommends every decoder support. The decoder's own
check is not enough: it skips raw and RLE blocks, it misreads a window log of 31 (the window overflows and the frame
fails as an invalid header), and a single-segment frame, whose content size is known up front, declares no window at
all. The decoder then holds the whole content as its window, releases no output until the frame ends, and past 8 MiB
grows its buffer one block at a time, copying it each time.

So `ZstdBlobInputStream` follows the frame layout over the raw bytes as the decoder reads them (frame header, block
headers, checksum; no compressed data) and refuses a frame before any of its blocks is decoded when its declared
window, or a single-segment frame's content size, is over 8 MiB. The same pass refuses a block size over the format's
128 KiB as `corrupt_zstd`, and tells a blob cut one to three bytes into its next frame's magic, where the decoder ends
quietly, as an early end. A streamed frame, which is what a log shipper writes, declares its window, and zstd sets it
from the level: 2 MiB at the default level 3, 8 MiB at level 19, 16 to 128 MiB at levels 20 to 22 or with long-distance
matching; a file compressed in one go at those levels can be single-segment up to the same sizes. A reference-encoded
fixture (`--long=24`, a 16 MiB window) pins the refusal and its code.

The stream is valid, so the refusal is `unsupported_format`, not `corrupt_zstd`: an operator filtering corrupt blobs
should not chase a shipper setting. Both are deterministic, so the blob is parked either way and is requeued after the
shipper's level is lowered and the blob rewritten, or once a decoder reads it.

- *Rejected: support larger windows.* aircompressor's limit is hard-coded, so it would need a fork, a different
  decoder, or a native one, and the native ones are rejected above. Large windows also work against the switch's
  purpose, which is to cut the shipper's compression CPU: levels 20 and above cost many times the CPU of the default
  level, and long-distance matching spends CPU and memory for a better ratio. The reference `zstd` decoder itself
  refuses windows over 128 MiB by default. If a larger window is ever worth it, that is a new change.
- *Rejected: `corrupt_zstd`.* It would name a valid stream as damaged data.

### `sync.blobs.format` counter in `LogParser`

The counter is tagged `format` with the values `gzip`, `zstd` and `unsupported`, and is incremented once the format
is decided. A zstd blob is decided by its first frame header, so one refused for its window counts as `unsupported`,
matching its ledger reason. `LogParser` already owns `sync.lines.oversized`, and every ingest path goes through it, so one
increment point covers them all. A per-path tag is left out: the `*.blobs.failed` counters already split by path,
and what a format switch needs is the ratio over time.

## Risks / Trade-offs

- [A headerless blob changes code from `corrupt_gzip` to `unsupported_format`] → This is called out as BREAKING
  in the proposal and in the release's upgrade guide. Recorded entries keep their code. Operators requeue by the
  new code.
- [An ADAS rollback past this release while zstd blobs remain] → The old release would park them as
  `corrupt_gzip`. The upgrade guide orders the rollback: switch the shipper back to gzip first, then roll ADAS
  back. Blobs already parked are requeued with `reason=corrupt_gzip` after upgrading again.
- [The decoder may not tell truncation from corruption] → Tests pin the decoder's behaviour on cut-off frames, a
  damaged block and a bad checksum. A cut-off stream is told apart by the blob read having ended. Had the two been
  indistinguishable, transient would be the safe side: a wrong transient retries until `sync.retry.max-attempts` and
  then parks, while a wrong deterministic would park a blob a retry could have read.
- [Memory from a frame with a huge window] → Every frame header is checked before its blocks are decoded, so a
  declared window or single-segment content size over 8 MiB is refused before anything is buffered, and the window
  held in memory stays within 8 MiB plus a block. Tests pin the refusal for raw-block frames, a window log of 31 and a
  single-segment frame of 8 MiB plus one byte.
- [A shipper set to level 20 or above, or to long-distance matching] → Every blob it streams declares a window over
  8 MiB and is parked as `unsupported_format`. The upgrade guide tells operators to keep the level at 19 or below
  (the default is 3), and `sync.blobs.format{format=unsupported}` rising together with `unsupported_format` entries
  shows it.
- [A Java decoder is slower than native] → This is accepted, as explained above. The ingest CPU per MB measured
  before and after a shipper switch will show whether it matters.

## Migration Plan

1. Release and deploy ADAS with this change. Nothing changes while the shipper still writes gzip:
   `sync.blobs.format{format=gzip}` grows, and the other tags stay at zero.
2. Switch the shipper's blob sink to zstd. Watch `sync.blobs.format{format=zstd}` rise as `gzip` falls, and keep
   the failure ledger free of `corrupt_zstd` and `unsupported_format`.
3. Rollback: revert the shipper to gzip, then let ADAS ingest the remaining zstd blobs. Roll ADAS back only after
   no zstd blob is still to be read, or requeue the parked ones after upgrading again.

No migration, no new configuration property, no new credential.

## Open Questions

None. How the decoder reports truncation, corruption and an oversized window was settled by probing it with blobs
from its own encoder and from the reference `zstd` command-line tool, and the `LogParser` tests pin the result.
