package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.blob.BlobClient;
import com.epam.aidial.analytics.blob.TestBlobSpans;
import com.epam.aidial.analytics.clickhouse.ClickHouseSpans;
import com.epam.aidial.analytics.clickhouse.UsageLogWriter;
import com.epam.aidial.analytics.configuration.BlobProperties;
import com.epam.aidial.analytics.configuration.ClickHouseProperties;
import com.epam.aidial.analytics.configuration.ClickHouseWriterProperties;
import com.epam.aidial.analytics.configuration.PollProperties;
import com.epam.aidial.analytics.configuration.SyncProperties;
import com.epam.aidial.analytics.service.BlobIngestor;
import com.epam.aidial.analytics.service.ClickHouseIngestLedger;
import com.epam.aidial.analytics.service.IngestFlushOrder;
import com.epam.aidial.analytics.service.IngestPathsTestAccess;
import com.epam.aidial.analytics.service.RequestDeltaStages;
import com.epam.aidial.analytics.sync.LogParser;
import com.epam.aidial.analytics.sync.delta.RequestBodyMode;
import com.epam.aidial.analytics.sync.mapping.SyncTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A poll cycle on several workers against a real ClickHouse ({@code openspec/specs/data-sync/spec.md}, "A poll cycle
 * ingests its blobs on a bounded number of workers" and the requirements beside it): every record lands once in each
 * target and every blob once in the ledger; an incremental reader paging on {@code (_ingested_at, event_id)} misses no
 * row while one worker's insert stalls, because the workers take turns to insert; and under {@code delta} a chat request
 * and its follow-up ingested by different workers rebuild exactly, whichever is written first.
 */
class ParallelPollIngestIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String BUCKET = "logs";
    private static final String USAGE_LOG = "dial_usage_log";
    private static final String PAYLOAD = "dial_usage_log_payload";
    private static final String FULL = "dial_usage_log_payload.request_body_full";
    private static final String STATUS = "dial_usage_log_payload.request_body_rebuild";

    @Autowired
    private ClickHouseIngestLedger ledger;
    @Autowired
    private UsageLogWriter usageLogWriter;
    @Autowired
    private List<SyncTarget> targets;
    @Autowired
    private IngestFlushOrder flushOrder;
    @Autowired
    private ClickHouseProperties clickHouseProperties;
    @Autowired
    private ClickHouseWriterProperties writerProperties;
    @Autowired
    private ClickHouseSpans clickHouseSpans;
    @Autowired
    private JsonMapper json;

    @TempDir
    private Path baseDir;
    private String pathPrefix;
    private String dayDirectory;

    @BeforeEach
    void cleanSlate() {
        truncate();
        clear(ClickHouseIngestLedger.TABLE);
        pathPrefix = "parallel-it-" + System.nanoTime();
        dayDirectory = pathPrefix + "/" + DateTimeFormatter.ofPattern("yyyy/MM/dd").format(today()) + "/";
    }

    /** Three workers and batches of two over nine two-record blobs: every record once per target, every blob once. */
    @Test
    void threeWorkersWriteEveryRecordOnceAndRecordEveryBlobOnce() throws Exception {
        for (int blob = 0; blob < 9; blob++) {
            writeBlob("b" + blob + ".log.gz", List.of(usageRecord("t" + blob + "-1"), usageRecord("t" + blob + "-2")));
        }
        BlobClient blobClient = blobClient();

        execute("SYSTEM STOP MERGES " + USAGE_LOG);
        execute("SYSTEM STOP MERGES " + PAYLOAD);
        execute("SYSTEM STOP MERGES " + ClickHouseIngestLedger.TABLE);
        try {
            assertThat(IngestPathsTestAccess.pollOnce(blobClient, ingestor(blobClient), usageLogWriter, syncProperties(2, RequestBodyMode.WHOLE),
                    pollProperties(3), ledger)).isTrue();

            assertThat(count(USAGE_LOG, "_source_file LIKE '" + pathPrefix + "%'")).isEqualTo(18);
            assertThat(count(USAGE_LOG, "_source_file LIKE '" + pathPrefix + "%'", "uniqExact(event_id)")).isEqualTo(18);
            assertThat(count(PAYLOAD, "event_id IN (SELECT event_id FROM " + USAGE_LOG + " WHERE _source_file LIKE '" + pathPrefix + "%')"))
                    .isEqualTo(18);
            assertThat(count(ClickHouseIngestLedger.TABLE, "blob_key LIKE '" + pathPrefix + "%'")).isEqualTo(9);
            assertThat(count(ClickHouseIngestLedger.TABLE, "blob_key LIKE '" + pathPrefix + "%'", "uniqExact(blob_key)")).isEqualTo(9);
        } finally {
            execute("SYSTEM START MERGES " + USAGE_LOG);
            execute("SYSTEM START MERGES " + PAYLOAD);
            execute("SYSTEM START MERGES " + ClickHouseIngestLedger.TABLE);
        }
    }

    /**
     * One worker's {@code dial_usage_log} insert stalls once more than 12 MiB of it has been sent: past 10 MiB ClickHouse
     * parses the stream in parallel, stamping each chunk's {@code _ingested_at} as it arrives, while none of them is visible
     * before the insert commits. The other workers' {@code dial_usage_log} inserts hold back until a second into the stall
     * (or fifteen seconds, since with the permit one of them may hold it and the stall cannot begin before it lets go),
     * so they are due while it lasts. A reader pages the table on {@code (_ingested_at, event_id)} with no safety
     * lag throughout, as an incremental scan does. Because the workers take turns, no other insert commits during the
     * stall, so the reader's cursor never passes the stalled rows and it returns every row exactly once. Were the inserts
     * allowed to overlap, the other workers' rows would commit during the stall with later stamps, the cursor would move
     * past them, and the stalled rows — committed afterwards with earlier stamps — would never be read.
     */
    @Test
    void incrementalReaderMissesNoRowWhileOneWorkersInsertStalls() throws Exception {
        // 8,000 rows of about 2 KiB each, so the stall point past 12 MiB lies inside the batch while the heap stays small.
        String padding = "c".repeat(2_048);
        List<String> big = new ArrayList<>();
        for (int i = 0; i < 8_000; i++) {
            big.add(usageRecord("big-" + i, padding));
        }
        writeBlob("a-big.log.gz", big);
        for (int blob = 0; blob < 4; blob++) {
            writeBlob("b" + blob + ".log.gz", List.of(usageRecord("small-" + blob + "-1"), usageRecord("small-" + blob + "-2")));
        }
        BlobClient blobClient = blobClient();
        AtomicBoolean stalled = new AtomicBoolean();
        CountDownLatch stallBegun = new CountDownLatch(1);
        UsageLogWriter stallingWriter = new UsageLogWriter(clickHouseProperties, writerProperties, json, clickHouseSpans, new SimpleMeterRegistry()) {
            @Override
            public void insert(String table, List<Map<String, Object>> rows) {
                if (!USAGE_LOG.equals(table)) {
                    super.insert(table, rows);
                } else if (String.valueOf(rows.getFirst().get("_source_file")).endsWith("a-big.log.gz")) {
                    super.insert(table, stalled.compareAndSet(false, true) ? stallingAt(rows, past(rows, 12 << 20), stallBegun) : rows);
                } else {
                    // A second into the stall, once the server has stamped the stalled insert's first chunks.
                    if (awaitQuietly(stallBegun, 15)) {
                        sleepQuietly(1_000);
                    }
                    super.insert(table, rows);
                }
            }
        };

        IncrementalReader reader = new IncrementalReader();
        Thread readerThread = Thread.ofPlatform().name("incremental-reader").start(reader);
        boolean polled;
        try {
            polled = IngestPathsTestAccess.pollOnce(blobClient, ingestor(blobClient), stallingWriter, syncProperties(100_000, RequestBodyMode.WHOLE),
                    pollProperties(3), ledger);
        } finally {
            reader.stop();
            readerThread.join(TimeUnit.SECONDS.toMillis(30));
        }
        reader.readOnce();

        assertThat(polled).isTrue();
        assertThat(stalled).isTrue();
        assertThat(reader.failure).isNull();
        Set<String> stored = new HashSet<>(queryColumn("SELECT toString(event_id) AS id FROM " + USAGE_LOG + " WHERE _source_file LIKE '"
                + pathPrefix + "%' SETTINGS final = 0"));
        assertThat(stored).hasSize(8_008);
        assertThat(reader.duplicates).isZero();
        assertThat(reader.seen).as("rows the incremental reader returned").containsExactlyInAnyOrderElementsOf(stored);
    }

    /** The follow-up's worker writes before its parent's worker reads: the follow-up is a root, and both rebuild exactly. */
    @Test
    void followUpWrittenBeforeItsParentIsStoredAsRootAndBothRebuild() throws Exception {
        assertDeltaPair(true);
    }

    /** The parent's worker writes before the follow-up's worker reads: the follow-up links to it, and both rebuild exactly. */
    @Test
    void parentWrittenFirstByAnotherWorkerIsFoundAndBothRebuild() throws Exception {
        assertDeltaPair(false);
    }

    /**
     * Two blobs on two workers under {@code delta}, batches of one: the blob read second waits in its open until the other
     * blob's payload row is stored, so which of the parent and the follow-up is written first is fixed.
     */
    private void assertDeltaPair(boolean followUpFirst) throws Exception {
        String parentBody = chatBody("{\"role\":\"user\",\"content\":\"u1\"}");
        String followUpBody = chatBody("{\"role\":\"user\",\"content\":\"u1\"},{\"role\":\"assistant\",\"content\":\"a1\"},"
                + "{\"role\":\"user\",\"content\":\"u2\"}");
        String parentTrace = "parent-" + System.nanoTime();
        String followUpTrace = "follow-up-" + System.nanoTime();
        writeBlob("parent.log.gz", List.of(chatRecord(parentTrace, "10:00:00", parentBody)));
        writeBlob("follow-up.log.gz", List.of(chatRecord(followUpTrace, "10:01:00", followUpBody)));
        String first = followUpFirst ? followUpTrace : parentTrace;
        String second = followUpFirst ? "parent.log.gz" : "follow-up.log.gz";

        CountDownLatch firstStored = new CountDownLatch(1);
        UsageLogWriter writer = new UsageLogWriter(clickHouseProperties, writerProperties, json, clickHouseSpans, new SimpleMeterRegistry()) {
            @Override
            public void insert(String table, List<Map<String, Object>> rows) {
                super.insert(table, rows);
                if (PAYLOAD.equals(table) && rows.stream().anyMatch(row -> first.equals(row.get("trace_id")))) {
                    firstStored.countDown();
                }
            }
        };
        BlobClient blobClient = new BlobClient(blobProperties(), TestBlobSpans.noop()) {
            @Override
            public InputStream openStream(String key) throws IOException {
                if (key.endsWith("/" + second)) {
                    try {
                        assertThat(firstStored.await(30, TimeUnit.SECONDS)).as("the first blob's payload row is stored").isTrue();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IOException(ex);
                    }
                }
                return super.openStream(key);
            }
        };
        SyncProperties syncProps = syncProperties(1, RequestBodyMode.DELTA);
        RequestDeltaStages delta = new RequestDeltaStages(syncProps, targets, writer, new SimpleMeterRegistry());
        BlobIngestor ingestor = new BlobIngestor(blobClient, new LogParser(json, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets, flushOrder, delta);

        assertThat(IngestPathsTestAccess.pollOnce(blobClient, ingestor, writer, syncProps, pollProperties(2), ledger)).isTrue();

        String parentPath = queryColumn("SELECT toString(request_hash) AS h FROM " + PAYLOAD + " WHERE trace_id = '" + parentTrace + "'").getFirst();
        String followUpParent = queryColumn("SELECT toString(request_parent_hash) AS h FROM " + PAYLOAD + " WHERE trace_id = '"
                + followUpTrace + "'").getFirst();
        if (followUpFirst) {
            assertThat(followUpParent).isEqualTo("00000000-0000-0000-0000-000000000000");
        } else {
            assertThat(followUpParent).isEqualTo(parentPath);
        }
        assertThat(json.readTree(rebuilt(parentTrace, "10:00:00"))).isEqualTo(json.readTree(parentBody));
        assertThat(json.readTree(rebuilt(followUpTrace, "10:01:00"))).isEqualTo(json.readTree(followUpBody));
    }

    /** The row's {@code request_body_full}, read through the structured query endpoint; its rebuild must not be partial. */
    private String rebuilt(String traceId, String timeOfDay) throws Exception {
        String millis = Long.toString(today().atTime(java.time.LocalTime.parse(timeOfDay)).toInstant(ZoneOffset.UTC).toEpochMilli());
        String body = """
                {"entity":"dial_usage_log","mode":"row",
                 "filter":{"op":"and","args":[
                   {"op":"eq","args":[{"type":"field","name":"trace_id"},{"type":"value","value_type":"string","value":"%s"}]},
                   {"op":"ge","args":[{"type":"field","name":"request_time"},{"type":"value","value_type":"timestamp","value":"%s"}]},
                   {"op":"le","args":[{"type":"field","name":"request_time"},{"type":"value","value_type":"timestamp","value":"%s"}]}]},
                 "select":[{"expr":{"type":"field","name":"%s"}},{"expr":{"type":"field","name":"%s"}}],
                 "page":{"type":"offset","offset":0,"limit":1}}""".formatted(traceId, millis, millis, FULL, STATUS);
        JsonNode rows = json.readTree(mockMvc.perform(post("/v1/queries/execute").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get(STATUS).asString()).isIn("stored", "rebuilt");
        return rows.get(0).get(FULL).asString();
    }

    /** Pages {@code dial_usage_log}'s test rows on {@code (_ingested_at, event_id)} with no lag, as an incremental scan does. */
    private final class IncrementalReader implements Runnable {
        private final Set<String> seen = new HashSet<>();
        private volatile boolean running = true;
        private volatile Throwable failure;
        private long cursorMillis = -1;
        private String cursorId = "";
        private int duplicates;

        @Override
        public void run() {
            try {
                while (running) {
                    readOnce();
                    Thread.sleep(20);
                }
            } catch (Throwable ex) {
                failure = ex;
            }
        }

        void stop() {
            running = false;
        }

        synchronized void readOnce() {
            String text = queryText("SELECT toUnixTimestamp64Milli(_ingested_at) AS v, toString(event_id) AS id FROM " + USAGE_LOG
                    + " WHERE _source_file LIKE '" + pathPrefix + "%' AND (toUnixTimestamp64Milli(_ingested_at), toString(event_id)) > ("
                    + cursorMillis + ", '" + cursorId + "') ORDER BY v, id SETTINGS final = 0");
            String[] lines = text.split("\n");
            for (int i = 2; i < lines.length; i++) {
                String[] cells = lines[i].split("\t");
                if (!seen.add(cells[1])) {
                    duplicates++;
                }
                cursorMillis = Long.parseLong(cells[0]);
                cursorId = cells[1];
            }
        }
    }

    /** The index of the first row past {@code bytes} of {@code rows}' serialized form; the batch must be longer than that. */
    private int past(List<Map<String, Object>> rows, long bytes) {
        long total = 0;
        for (int i = 0; i < rows.size(); i++) {
            total += json.writeValueAsBytes(rows.get(i)).length + 1;
            if (total > bytes) {
                return i + 1;
            }
        }
        throw new AssertionError("the stalled batch holds only " + total + " bytes; it must exceed " + bytes);
    }

    private static boolean awaitQuietly(CountDownLatch latch, int seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * {@code rows}, read by the insert's stream with a pause before row {@code at}: the whole insert waits there, after
     * signalling {@code begun}.
     */
    private static List<Map<String, Object>> stallingAt(List<Map<String, Object>> rows, int at, CountDownLatch begun) {
        return new AbstractList<>() {
            @Override
            public Map<String, Object> get(int index) {
                if (index == at) {
                    begun.countDown();
                    sleepQuietly(3_000);
                }
                return rows.get(index);
            }

            @Override
            public int size() {
                return rows.size();
            }
        };
    }

    private BlobIngestor ingestor(BlobClient blobClient) {
        return new BlobIngestor(blobClient, new LogParser(json, SyncProperties.DEFAULT_MAX_LINE_BYTES), targets, flushOrder);
    }

    private BlobClient blobClient() {
        return new BlobClient(blobProperties(), TestBlobSpans.noop());
    }

    private BlobProperties blobProperties() {
        return new BlobProperties("filesystem", null, null, BUCKET, null, Map.of("jclouds.filesystem.basedir", baseDir.toString()));
    }

    private SyncProperties syncProperties(int batchSize, RequestBodyMode mode) {
        return new SyncProperties("-", 0, batchSize, 268435456L, SyncProperties.DEFAULT_MAX_LINE_BYTES, pathPrefix, "yyyy/MM/dd",
                "'date='yyyy-MM-dd", false, List.of(), null, null, mode, null);
    }

    private static PollProperties pollProperties(int workers) {
        return new PollProperties(true, "-", Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ZERO, Duration.ofMinutes(10), "day", workers);
    }

    private long count(String table, String condition) {
        return count(table, condition, "count()");
    }

    private long count(String table, String condition, String aggregate) {
        return Long.parseLong(queryScalar("SELECT " + aggregate + " AS c FROM " + table + " WHERE " + condition + " SETTINGS final = 0", "c"));
    }

    private List<String> queryColumn(String sql) {
        String[] lines = queryText(sql).split("\n");
        List<String> values = new ArrayList<>();
        for (int i = 2; i < lines.length; i++) {
            values.add(lines[i]);
        }
        return values;
    }

    private void writeBlob(String fileName, List<String> records) throws Exception {
        Path file = baseDir.resolve(BUCKET).resolve(dayDirectory + fileName);
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file);
                GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write((String.join("\n", records) + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static String usageRecord(String traceId) {
        return usageRecord(traceId, "chat-" + traceId);
    }

    /** A usage-log record whose {@code chat_id} is {@code chatId}: a column only {@code dial_usage_log} stores. */
    private static String usageRecord(String traceId, String chatId) {
        return "{\"project\":{\"id\":\"parallel-it\"},\"chat\":{\"id\":\"" + chatId + "\"},\"request\":{\"uri\":\"/chat/completions\",\"time\":\"" + today()
                + "T00:00:01\"},\"response\":{\"status\":200},\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }

    private static String chatRecord(String traceId, String timeOfDay, String body) {
        return "{\"project\":{\"id\":\"parallel-it\"},\"user\":{\"id\":\"user-aa\"},\"request\":{\"uri\":\"/openai/deployments/m/chat/completions\","
                + "\"time\":\"" + today() + "T" + timeOfDay + "\",\"body\":" + JsonMapper.builder().build().writeValueAsString(body)
                + "},\"response\":{\"status\":200},\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }

    private static String chatBody(String messages) {
        return "{\"model\":\"m\",\"messages\":[" + messages + "]}";
    }
}
