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
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

        Run sequential = ingest(baseDir, blobs, 1, ParallelWork.SEQUENTIAL);
        Run parallel = ingest(baseDir, blobs, 4, pool(4));

        assertThat(sequential.writer.insertCalls).isGreaterThan(BLOBS); // the batches are small enough to split blobs
        assertThat(sequential.outcomes).contains("failed:" + blobs.get(BROKEN_BLOB).name());
        assertThat(parallel.outcomes).isEqualTo(sequential.outcomes);
        assertThat(parallel.writer.insertCalls).isEqualTo(sequential.writer.insertCalls);
        for (String table : List.of("dial_usage_log", "dial_usage_log_payload")) {
            assertThat(comparable(parallel.writer.rowsFor(table))).as(table).isEqualTo(comparable(sequential.writer.rowsFor(table)));
        }
        // The run did link follow-up turns, so the comparison covers the delta stage, not just whole bodies.
        assertThat(sequential.writer.rowsFor("dial_usage_log_payload")).anySatisfy(row -> assertThat(row.get("request_parent_hash")).isNotNull());
    }

    @Test
    void onlyTheNextBlobCanBeIngested(@TempDir Path baseDir) throws Exception {
        List<BlobListing> blobs = writeBlobs(baseDir, new Random(11));
        BlobIngestor ingestor = ingestor(baseDir, new RecordingWriter(), ParallelWork.SEQUENTIAL);
        try (OrderedBlobReader reader = ingestor.readAhead(blobs, 3)) {
            RunSink sink = ingestor.newRunSink(new RecordingWriter(), 1000, 268_435_456L);
            assertThatThrownBy(() -> reader.ingest(blobs.get(1), sink)).isInstanceOf(IllegalStateException.class);
        }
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
        try (OrderedBlobReader reader = ingestor.readAhead(blobs, 3)) {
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
    private Run ingest(Path baseDir, List<BlobListing> blobs, int threads, ParallelWork parallel) throws Exception {
        RecordingWriter writer = emptyPayloadTable();
        BlobIngestor ingestor = ingestor(baseDir, writer, parallel);
        RunSink sink = ingestor.newRunSink(writer, 9, 268_435_456L);
        List<String> outcomes = new ArrayList<>();
        try (OrderedBlobReader reader = threads > 1 ? ingestor.readAhead(blobs, threads) : null) {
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
