package com.epam.aidial.analytics.service;

import com.clickhouse.client.api.query.GenericRecord;
import com.epam.aidial.analytics.blob.BlobClient;
import com.epam.aidial.analytics.blob.BlobListing;
import com.epam.aidial.analytics.blob.TestBlobSpans;
import com.epam.aidial.analytics.configuration.BlobProperties;
import com.epam.aidial.analytics.configuration.IngestParallelism;
import com.epam.aidial.analytics.configuration.SyncProperties;
import com.epam.aidial.analytics.sync.LogParser;
import com.epam.aidial.analytics.sync.delta.ParallelWork;
import com.epam.aidial.analytics.sync.delta.RequestBodyMode;
import com.epam.aidial.analytics.sync.inline.InlineFilesPolicy;
import com.epam.aidial.analytics.sync.mapping.DeriverRegistry;
import com.epam.aidial.analytics.sync.mapping.MappingConfig;
import com.epam.aidial.analytics.sync.mapping.MappingEngine;
import com.epam.aidial.analytics.sync.mapping.MappingFileLoader;
import com.epam.aidial.analytics.sync.mapping.SyncTarget;
import com.epam.aidial.analytics.sync.mapping.TransformRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Reading a run's blobs ahead on several threads writes exactly what reading them one by one writes: the same rows, in
 * the same order, through the same inserts — request-delta links included, and whatever the flushes split.
 */
class OrderedBlobReaderTest {

    private static final String BUCKET = "logs";
    private static final int BLOBS = 14;
    /** The blob cut off part-way, so its read fails after some records. */
    private static final int BROKEN_BLOB = 6;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final List<IngestParallelism> pools = new ArrayList<>();

    @AfterEach
    void shutdownPools() {
        pools.forEach(IngestParallelism::shutdown);
    }

    @Test
    void readingAheadWritesWhatReadingOneByOneWrites(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = writeBlobs(baseDir, new Random(7));

        Run sequential = ingest(baseDir, blobs, 1, ParallelWork.SEQUENTIAL, IngestParallelism.DEFAULT_READ_AHEAD_BYTES);
        Run parallel = ingest(baseDir, blobs, 4, pool(4), IngestParallelism.DEFAULT_READ_AHEAD_BYTES);
        // The smallest budget: one chunk handed over at a time, the most waiting.
        Run smallest = ingest(baseDir, blobs, 4, pool(4), IngestParallelism.MIN_READ_AHEAD_BYTES);

        assertThat(sequential.writer.insertCalls).isGreaterThan(BLOBS); // the batches are small enough to split blobs
        assertThat(sequential.outcomes).contains("failed:" + blobs.get(BROKEN_BLOB).name());
        for (Run run : List.of(parallel, smallest)) {
            assertThat(run.outcomes).isEqualTo(sequential.outcomes);
            assertThat(run.writer.insertCalls).isEqualTo(sequential.writer.insertCalls);
            for (String table : List.of("dial_usage_log", "dial_usage_log_payload")) {
                assertThat(comparable(run.writer.rowsFor(table))).as(table).isEqualTo(comparable(sequential.writer.rowsFor(table)));
            }
        }
        // The run did link follow-up turns, so the comparison covers the delta stage, not just whole bodies.
        assertThat(sequential.writer.rowsFor("dial_usage_log_payload")).anySatisfy(row -> assertThat(row.get("request_parent_hash")).isNotNull());
    }

    @Test
    void onlyTheNextBlobCanBeIngested(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = writeBlobs(baseDir, new Random(11));
        BlobIngestor ingestor = ingestor(baseDir, new RecordingWriter(), ParallelWork.SEQUENTIAL);
        try (OrderedBlobReader reader = ingestor.readAhead(blobs, 3, IngestParallelism.DEFAULT_READ_AHEAD_BYTES)) {
            RunSink sink = ingestor.newRunSink(new RecordingWriter(), 1000, 268_435_456L);
            assertThatThrownBy(() -> reader.ingest(blobs.get(1), sink)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void theReadAheadBudgetIsCountedInChunks() {
        assertThat(OrderedBlobReader.queuedChunks(12L * 1024 * 1024)).isEqualTo(2);
        assertThat(OrderedBlobReader.queuedChunks(IngestParallelism.DEFAULT_READ_AHEAD_BYTES)).isEqualTo(15);
        assertThat(OrderedBlobReader.queuedChunks(IngestParallelism.MIN_READ_AHEAD_BYTES)).isEqualTo(1);
        assertThat(OrderedBlobReader.queuedChunks(160L * 1024 * 1024)).isEqualTo(39);
        assertThat(OrderedBlobReader.queuedChunks(IngestParallelism.MAX_READ_AHEAD_BYTES)).isEqualTo(255);
    }

    /**
     * A reading thread stops once it holds its budget of lines ahead of the ingesting thread, and reads a blob that fits
     * the budget to its end: 1 MiB lines make chunks of four lines, so 12 MiB holds two chunks handed over
     * and a third waiting to be handed over.
     */
    @Test
    void readingThreadReadsAheadUpToItsBudget(@TempDir Path baseDir) throws Exception {
        BlobListing blob = writeLargeBlob(baseDir, 20);

        assertThat(linesReadAhead(baseDir, blob, 12L * 1024 * 1024, 12)).isEqualTo(12);
        assertThat(linesReadAhead(baseDir, blob, 32L * 1024 * 1024, 20)).isEqualTo(20);
    }

    /** A worker that ends without handing over how its read ended fails its blob instead of leaving the run waiting. */
    @Test
    void workerEndingWithoutItsEndFailsTheBlob(@TempDir Path baseDir) throws Exception {
        BlobListing blob = writeLargeBlob(baseDir, 2);
        BlobIngestor ingestor = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                IngestFlushOrder.NONE) {
            @Override
            IngestResult read(String blobName, RecordRows records) {
                return OrderedBlobReaderTest.<RuntimeException>sneakyThrow(new Exception("checked, past the compiler"));
            }
        };
        try (OrderedBlobReader reader = ingestor.readAhead(List.of(blob), 2, IngestParallelism.DEFAULT_READ_AHEAD_BYTES)) {
            RunSink sink = ingestor.newRunSink(new RecordingWriter(), 1000, 268_435_456L);
            assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                    assertThatThrownBy(() -> reader.ingest(blob, sink)).isInstanceOf(IllegalStateException.class)
                            .hasRootCauseMessage("checked, past the compiler"));
        }
    }

    /**
     * A read-ahead that waited for room and then lost its download opens the blob again and hands over only the records
     * after the last one it took: the run writes what one thread writes, and no blob fails.
     */
    @Test
    void stalledReadThatFailsIsResumed(@TempDir Path baseDir) throws Exception {
        // Malformed lines before the stall and after the failure, so the skipped lines a resumed read reports are compared too.
        List<BlobListing> blobs = List.of(writeSmallBlob(baseDir), writeLargeBlob(baseDir, 20, 5, 18));
        // The large blob's worker waits after 12 records (a 12MB budget), then fails on record 16 the first time.
        FlakyReads flaky = new FlakyReads(baseDir, blobs.get(1).name(), 16, true);

        RecordingWriter parallel = new RecordingWriter();
        List<String> outcomes = ingestAhead(flaky.ingestor, blobs, parallel, () -> flaky.awaitStalledAt(12));

        RecordingWriter sequential = new RecordingWriter();
        BlobIngestor plain = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                IngestFlushOrder.NONE);
        RunSink sink = plain.newRunSink(sequential, 1000, 268_435_456L);
        List<String> expected = new ArrayList<>();
        for (BlobListing listing : blobs) {
            expected.add(listing.name() + ":" + describe(plain.ingest(listing, sink)));
        }
        sink.flush();

        assertThat(flaky.opens.get()).isEqualTo(2);
        assertThat(outcomes).isEqualTo(expected);
        assertThat(outcomes.get(1)).contains("rowsSkipped=2");
        for (String table : List.of("dial_usage_log", "dial_usage_log_payload")) {
            assertThat(comparable(parallel.rowsFor(table))).as(table).isEqualTo(comparable(sequential.rowsFor(table)));
        }
        assertThat(parallel.rowsFor("dial_usage_log")).hasSize(21);
    }

    /** A read that fails before it ever waited for room fails its blob, as on one thread: nothing suggests a stall. */
    @Test
    void readFailingBeforeItWaitedFailsTheBlob(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = List.of(writeLargeBlob(baseDir, 20));
        FlakyReads flaky = new FlakyReads(baseDir, blobs.getFirst().name(), 3, true);

        List<String> outcomes = ingestAhead(flaky.ingestor, blobs, new RecordingWriter(), () -> { });

        assertThat(flaky.opens.get()).isEqualTo(1);
        assertThat(outcomes).containsExactly("failed:" + blobs.getFirst().name());
    }

    /** A blob cut off at the same place on every open fails after one extra open, not after every resume allowed. */
    @Test
    void readFailingAgainWithoutGettingFurtherFailsTheBlob(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = List.of(writeSmallBlob(baseDir), writeLargeBlob(baseDir, 20));
        FlakyReads flaky = new FlakyReads(baseDir, blobs.get(1).name(), 16, false);

        List<String> outcomes = ingestAhead(flaky.ingestor, blobs, new RecordingWriter(), () -> flaky.awaitStalledAt(12));

        assertThat(flaky.opens.get()).isEqualTo(2);
        assertThat(outcomes.get(1)).isEqualTo("failed:" + blobs.get(1).name());
    }

    /** A worker cancelled while its queue has room stops at its next hand-over instead of reading its blob to the end. */
    @Test
    void cancelledWorkerStopsAtItsNextHandOver(@TempDir Path baseDir) throws Exception {
        BlobListing blob = writeLargeBlob(baseDir, 20);
        AtomicLong records = new AtomicLong();
        BlobIngestor base = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                IngestFlushOrder.NONE);
        BlobIngestor slow = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                IngestFlushOrder.NONE) {
            @Override
            IngestResult read(String blobName, RecordRows rows) throws IOException {
                return base.read(blobName, (line, bytes, mapped) -> {
                    // Busy, not sleeping, so only the hand-over can notice the interrupt.
                    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(40);
                    while (System.nanoTime() < until) {
                        Thread.onSpinWait();
                    }
                    records.incrementAndGet();
                    rows.accept(line, bytes, mapped);
                });
            }
        };
        // A budget the whole blob fits, so the queue always has room.
        OrderedBlobReader reader = slow.readAhead(List.of(blob), 1, 80L * 1024 * 1024);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (records.get() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        reader.close();
        Thread.sleep(1500);

        // Chunks hold four 1 MiB records: the worker stops at the hand-over after record 4, far short of 20.
        assertThat(records.get()).isLessThanOrEqualTo(8);
    }

    /** An error on a reading thread reaches the ingesting thread as itself, as it does when that thread reads the blob. */
    @Test
    void anErrorWhileReadingIsRaisedUnwrapped(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = writeBlobs(baseDir, new Random(13));
        BlobClient failing = new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop()) {
            @Override
            public InputStream openStream(String key) {
                throw new OutOfMemoryError("test");
            }
        };
        BlobIngestor ingestor = new BlobIngestor(failing, new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                IngestFlushOrder.NONE);
        try (OrderedBlobReader reader = ingestor.readAhead(blobs, 3, IngestParallelism.DEFAULT_READ_AHEAD_BYTES)) {
            RunSink sink = ingestor.newRunSink(new RecordingWriter(), 1000, 268_435_456L);
            assertThatThrownBy(() -> reader.ingest(blobs.getFirst(), sink)).isInstanceOf(OutOfMemoryError.class).hasMessage("test");
        }
    }

    private IngestParallelism pool(int threads) {
        IngestParallelism pool = new IngestParallelism(threads);
        pools.add(pool);
        return pool;
    }

    /** What a run wrote, and how each blob ended. */
    private record Run(RecordingWriter writer, List<String> outcomes) {
    }

    /** Ingests {@code blobs} in order into one sink, as a poll cycle does, catching a single blob's failure. */
    private Run ingest(Path baseDir, List<BlobListing> blobs, int threads, ParallelWork parallel, long readAheadBytes) throws Exception {
        RecordingWriter writer = emptyPayloadTable();
        BlobIngestor ingestor = ingestor(baseDir, writer, parallel);
        RunSink sink = ingestor.newRunSink(writer, 9, 268_435_456L);
        List<String> outcomes = new ArrayList<>();
        try (OrderedBlobReader reader = threads > 1 ? ingestor.readAhead(blobs, threads, readAheadBytes) : null) {
            for (BlobListing listing : blobs) {
                try {
                    BlobIngestor.IngestResult result = reader == null ? ingestor.ingest(listing, sink) : reader.ingest(listing, sink);
                    outcomes.add(listing.name() + ":" + result.rowsInserted() + "/" + result.rowsSkipped());
                } catch (IOException | RuntimeException ex) {
                    outcomes.add("failed:" + listing.name());
                }
            }
        }
        sink.flush();
        return new Run(writer, outcomes);
    }

    /**
     * Starts reading {@code blob} ahead with {@code readAheadBytes}, ingests nothing, and returns how many lines the
     * reading thread read once it reached {@code expected} lines and then stopped.
     */
    private int linesReadAhead(Path baseDir, BlobListing blob, long readAheadBytes, int expected) throws Exception {
        AtomicInteger lines = new AtomicInteger();
        BlobIngestor base = ingestor(baseDir, new RecordingWriter(), ParallelWork.SEQUENTIAL);
        BlobIngestor counting = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES),
                targets(), IngestFlushOrder.NONE) {
            @Override
            IngestResult read(String blobName, RecordRows records) throws IOException {
                return base.read(blobName, (line, bytes, rows) -> {
                    lines.incrementAndGet();
                    records.accept(line, bytes, rows);
                });
            }
        };
        try (OrderedBlobReader ignored = counting.readAhead(List.of(blob), 1, readAheadBytes)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (lines.get() < expected && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            // Long enough for a thread that had not stopped to read on.
            Thread.sleep(300);
            return lines.get();
        }
    }

    /** What a blob's ingest reported, skipped lines included. */
    private static String describe(BlobIngestor.IngestResult result) {
        return "rowsInserted=" + result.rowsInserted() + " rowsSkipped=" + result.rowsSkipped() + " rowsDropped=" + result.rowsDropped()
                + " skipped=" + result.skipped().describe();
    }

    /**
     * Reads blobs ahead on two threads with a 12MB budget into one sink, recording each blob as {@code <name>:<result>}
     * or {@code failed:<name>}.
     */
    private static List<String> ingestAhead(BlobIngestor ingestor, List<BlobListing> blobs, RecordingWriter writer, ThrowingRunnable beforeIngest)
            throws Exception {
        RunSink sink = ingestor.newRunSink(writer, 1000, 268_435_456L);
        List<String> outcomes = new ArrayList<>();
        try (OrderedBlobReader reader = ingestor.readAhead(blobs, 2, 12L * 1024 * 1024)) {
            beforeIngest.run();
            for (BlobListing listing : blobs) {
                try {
                    outcomes.add(listing.name() + ":" + describe(reader.ingest(listing, sink)));
                } catch (IOException ex) {
                    outcomes.add("failed:" + listing.name());
                }
            }
        }
        sink.flush();
        return outcomes;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * An ingestor whose read of one blob fails with an {@link IOException} on its {@code failOnRecord}-th record: on the
     * first open only, or on every open.
     */
    private final class FlakyReads {
        final AtomicInteger opens = new AtomicInteger();
        /** The most records the flaky blob's first open reached. */
        final AtomicLong recordsReached = new AtomicLong();
        final BlobIngestor ingestor;

        /** Waits until the flaky blob's worker reached {@code records}, then long enough for it to block handing over. */
        void awaitStalledAt(long records) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (recordsReached.get() < records && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            Thread.sleep(300);
        }

        FlakyReads(Path baseDir, String flakyBlob, long failOnRecord, boolean firstOpenOnly) {
            BlobIngestor base = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                    IngestFlushOrder.NONE);
            this.ingestor = new BlobIngestor(blobClient(baseDir), new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets(),
                    IngestFlushOrder.NONE) {
                @Override
                IngestResult read(String blobName, RecordRows records) throws IOException {
                    if (!blobName.equals(flakyBlob)) {
                        return base.read(blobName, records);
                    }
                    boolean first = opens.incrementAndGet() == 1;
                    AtomicLong seen = new AtomicLong();
                    try {
                        return base.read(blobName, (line, bytes, rows) -> {
                            if ((first || !firstOpenOnly) && seen.incrementAndGet() == failOnRecord) {
                                throw new DroppedDownload();
                            }
                            if (first) {
                                recordsReached.set(seen.get());
                            }
                            records.accept(line, bytes, rows);
                        });
                    } catch (DroppedDownload dropped) {
                        throw new IOException("Connection reset");
                    }
                }
            };
        }
    }

    /** Stands in for a download the store dropped, raised where the records are handed over. */
    private static final class DroppedDownload extends RuntimeException {
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> BlobIngestor.IngestResult sneakyThrow(Throwable error) throws T {
        throw (T) error;
    }

    /** One blob of a single small record. */
    private BlobListing writeSmallBlob(Path baseDir) throws IOException {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        String key = "logs/" + day.replace('-', '/') + "/small.log.gz";
        Path file = baseDir.resolve(BUCKET).resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, gzip(line("small-0", day + "T00:30:00.000", chatBody(List.of("system", "user hi")), "u0")));
        return new BlobListing(key, Instant.parse(day + "T00:00:00Z"));
    }

    /** One blob of {@code lines} records, each with a request body of about 1 MiB. */
    private BlobListing writeLargeBlob(Path baseDir, int lines) throws IOException {
        return writeLargeBlob(baseDir, lines, new int[0]);
    }

    /** One blob of {@code lines} records of about 1 MiB, with a malformed line after each record numbered in {@code malformedAfter}. */
    private BlobListing writeLargeBlob(Path baseDir, int lines, int... malformedAfter) throws IOException {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        String body = chatBody(List.of("system", "user " + "x".repeat(1024 * 1024)));
        List<String> records = new ArrayList<>();
        for (int r = 0; r < lines; r++) {
            records.add(line("large-" + r, String.format("%sT01:00:%02d.000", day, r), body, "u0"));
            if (Arrays.stream(malformedAfter).anyMatch(after -> after == records.size() - malformedCount(records))) {
                records.add("{not json");
            }
        }
        String key = "logs/" + day.replace('-', '/') + "/large.log.gz";
        Path file = baseDir.resolve(BUCKET).resolve(key);
        Files.createDirectories(file.getParent());
        Files.write(file, gzip(String.join("\n", records)));
        return new BlobListing(key, Instant.parse(day + "T00:00:00Z"));
    }

    private static long malformedCount(List<String> lines) {
        return lines.stream().filter("{not json"::equals).count();
    }

    private static BlobClient blobClient(Path baseDir) {
        return new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop());
    }

    private BlobIngestor ingestor(Path baseDir, RecordingWriter writer, ParallelWork parallel) {
        List<SyncTarget> targets = targets();
        SyncProperties properties = new SyncProperties("-", 0, 1000, 268_435_456L, SyncProperties.DEFAULT_MAX_LINE_BYTES, "logs", "yyyy/MM/dd",
                "'date='yyyy-MM-dd", false, List.of(new SyncProperties.Target("dial_usage_log", "classpath:mapping/dial-usage-log.yaml")),
                false, null, RequestBodyMode.DELTA, null);
        BlobClient blobClient = new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop());
        return new BlobIngestor(blobClient, new LogParser(jsonMapper, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets,
                IngestFlushOrder.NONE, new RequestDeltaStages(properties, targets, writer, new SimpleMeterRegistry(), parallel));
    }

    private static RecordingWriter emptyPayloadTable() {
        return new RecordingWriter() {
            @Override
            public List<GenericRecord> query(String sql, Map<String, Object> params) {
                return List.of();
            }

            @Override
            public Map<String, String> describeTable(String table) {
                return Map.of("request_hash", "UUID", "request_parent_hash", "UUID", "request_ancestor_hashes", "Array(UUID)",
                        "request_cache_control", "Nullable(String)");
            }
        };
    }

    /**
     * Blobs of interleaved conversations whose histories grow turn by turn, so follow-ups link to turns in earlier
     * blobs and batches; one blob has a malformed line and one is cut off part-way.
     */
    private List<BlobListing> writeBlobs(Path baseDir, Random random) throws IOException {
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        List<List<String>> histories = new ArrayList<>();
        for (int s = 0; s < 6; s++) {
            histories.add(new ArrayList<>(List.of("system " + s)));
        }
        List<BlobListing> blobs = new ArrayList<>();
        int trace = 0;
        for (int b = 0; b < BLOBS; b++) {
            List<String> lines = new ArrayList<>();
            for (int r = 0; r < 12; r++) {
                int session = random.nextInt(histories.size());
                List<String> history = histories.get(session);
                history.add("user " + session + "." + history.size() + " " + "x".repeat(random.nextInt(200)));
                String time = String.format("%sT%02d:%02d:%02d.000", day, 1 + b, r, random.nextInt(60));
                lines.add(line("t" + (trace++), time, chatBody(history), "u" + (session % 2)));
                history.add("assistant " + session + "." + history.size());
                if (b == 3 && r == 5) {
                    lines.add("{not json");
                }
            }
            byte[] blob = gzip(String.join("\n", lines));
            if (b == BROKEN_BLOB) {
                blob = Arrays.copyOf(blob, blob.length / 2);
            }
            String key = "logs/" + day.replace('-', '/') + "/blob-" + String.format("%02d", b) + ".log.gz";
            Path file = baseDir.resolve(BUCKET).resolve(key);
            Files.createDirectories(file.getParent());
            Files.write(file, blob);
            blobs.add(new BlobListing(key, Instant.parse(day + "T00:00:00Z").plusSeconds(b)));
        }
        return blobs;
    }

    private String chatBody(List<String> history) {
        ObjectNode body = jsonMapper.createObjectNode().put("model", "m");
        ArrayNode messages = body.putArray("messages");
        for (int i = 0; i < history.size(); i++) {
            messages.addObject().put("role", i == 0 ? "system" : i % 2 == 1 ? "user" : "assistant").put("content", history.get(i));
        }
        return jsonMapper.writeValueAsString(body);
    }

    private String line(String traceId, String time, String requestBody, String user) {
        ObjectNode record = jsonMapper.createObjectNode();
        record.put("deployment", "d").putObject("project").put("id", "p");
        record.putObject("user").put("id", user);
        record.putObject("trace").put("trace_id", traceId).put("core_span_id", "s-" + traceId);
        record.putObject("request").put("method", "POST").put("uri", "/openai/deployments/m/chat/completions").put("time", time)
                .put("body", requestBody);
        record.putObject("response").put("status", "200");
        return jsonMapper.writeValueAsString(record);
    }

    private static byte[] gzip(String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream out = new GZIPOutputStream(bytes)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private List<SyncTarget> targets() {
        TransformRegistry transforms = new TransformRegistry();
        DeriverRegistry derivers = new DeriverRegistry(jsonMapper);
        MappingFileLoader loader = new MappingFileLoader(new DefaultResourceLoader(), transforms, derivers);
        MappingConfig dial = loader.load("classpath:mapping/dial-usage-log.yaml");
        MappingConfig payload = loader.load("classpath:mapping/dial-usage-log-payload.yaml");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        InlineFilesPolicy inlineFiles = InlineFilesPolicy.keep();
        return List.of(
                new SyncTarget("dial_usage_log", dial, new MappingEngine(dial, transforms, derivers, inlineFiles, "dial_usage_log", registry)),
                new SyncTarget("dial_usage_log_payload", payload,
                        new MappingEngine(payload, transforms, derivers, inlineFiles, "dial_usage_log_payload", registry)));
    }

    /** Rows as comparable values: array columns compare by content, and keys in one order. */
    private static List<Map<String, String>> comparable(List<Map<String, Object>> rows) {
        List<Map<String, String>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, String> values = new TreeMap<>();
            row.forEach((key, value) -> values.put(key, value != null && value.getClass().isArray()
                    ? Arrays.deepToString(new Object[] {value}) : String.valueOf(value)));
            out.add(new LinkedHashMap<>(values));
        }
        return out;
    }
}
