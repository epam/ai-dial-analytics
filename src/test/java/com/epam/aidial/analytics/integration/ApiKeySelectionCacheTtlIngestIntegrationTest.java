package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.blob.BlobClient;
import com.epam.aidial.analytics.blob.TestBlobSpans;
import com.epam.aidial.analytics.clickhouse.UsageLogWriter;
import com.epam.aidial.analytics.configuration.BlobProperties;
import com.epam.aidial.analytics.configuration.PollProperties;
import com.epam.aidial.analytics.configuration.SyncProperties;
import com.epam.aidial.analytics.service.BlobIngestor;
import com.epam.aidial.analytics.service.ClickHouseIngestLedger;
import com.epam.aidial.analytics.service.IngestFlushOrder;
import com.epam.aidial.analytics.service.IngestPathsTestAccess;
import com.epam.aidial.analytics.sync.LogParser;
import com.epam.aidial.analytics.sync.mapping.SyncTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The producer's API key, router pick and cache writes per TTL end to end: a gzip blob read by the poller, mapped by the
 * shipped mapping and written to the real {@code dial_usage_log}, whose columns come from {@code V23}. Each lands as
 * reported, absence reads NULL (or {@code {}} for the {@code JSON} column), and a TTL never seen before is read through
 * the query API with no schema change.
 */
class ApiKeySelectionCacheTtlIngestIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String BUCKET = "logs";
    private static final String PATH_PREFIX = "key-selection-it";

    @Autowired
    private ClickHouseIngestLedger ledger;
    @Autowired
    private UsageLogWriter usageLogWriter;
    @Autowired
    private List<SyncTarget> targets;
    @Autowired
    private IngestFlushOrder flushOrder;

    @Test
    void reportedKeyRouterPickAndTtlSplitLandVerbatimAndReadThroughTheQueryApi(@TempDir Path baseDir) throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String suffix = Long.toString(System.nanoTime());
        String key = PATH_PREFIX + "/" + DateTimeFormatter.ofPattern("yyyy/MM/dd").format(today) + "/rows-" + suffix + ".log.gz";
        String deployment = "key-selection-it-" + suffix;
        writeBlob(baseDir.resolve(BUCKET).resolve(key), String.join("\n",
                record(today, deployment, "t-served", "\"api_key\":{\"id\":\"keys/platform/app-a\","
                        + "\"uid\":\"00000000-0000-4000-8000-000000000001\"},"
                        + "\"selection\":{\"router\":\"router-a\",\"attempt\":2},", "{\"1h\":300,\"5m\":200}"),
                record(today, deployment, "t-router", "\"api_key\":{\"id\":\"keys/platform/app-a\"},", null),
                record(today, deployment, "t-token", "", "{\"5m\":50}"),
                record(today, deployment, "t-new-ttl", "", "{\"24h\":100}"),
                record(today, deployment, "t-older", "", null)) + "\n");

        poll(baseDir);

        assertThat(row(deployment, "t-served")).isEqualTo("keys/platform/app-a|router-a|2|300|200");
        assertThat(uid(deployment, "t-served")).isEqualTo("00000000-0000-4000-8000-000000000001");
        // The router's own row carries the key but no pick; this key, from a config file, has no uid.
        assertThat(row(deployment, "t-router")).isEqualTo("keys/platform/app-a|<null>|<null>|0|0");
        assertThat(uid(deployment, "t-router")).isEqualTo("<null>");
        assertThat(uid(deployment, "t-token")).isEqualTo("<null>");
        // A token caller: no key; its split still lands.
        assertThat(row(deployment, "t-token")).isEqualTo("<null>|<null>|<null>|0|50");
        // A producer predating the fields: NULL, and the empty object.
        assertThat(row(deployment, "t-older")).isEqualTo("<null>|<null>|<null>|0|0");
        assertThat(queryScalar(ttlJson(deployment, "t-older"), "j")).isEqualTo("{}");

        // A TTL never seen before, summed through the DSL with no schema or mapping change.
        mockMvc.perform(post("/v1/queries/execute").contentType(MediaType.APPLICATION_JSON).content("""
                        {
                          "entity": "dial_usage_log",
                          "mode": "aggregate",
                          "filter": { "op": "eq", "args": [ { "type": "field", "name": "deployment" },
                              { "type": "value", "value_type": "string", "value": "%s" } ] },
                          "select": [
                            { "expr": { "type": "fn", "name": "sum", "args": [ { "type": "fn", "name": "json_extract_long", "args": [
                                { "type": "field", "name": "cache_creation_tokens_by_ttl" },
                                { "type": "value", "value_type": "string", "value": "5m" } ] } ] }, "as": "five_minutes" },
                            { "expr": { "type": "fn", "name": "sum", "args": [ { "type": "fn", "name": "json_extract_long", "args": [
                                { "type": "field", "name": "cache_creation_tokens_by_ttl" },
                                { "type": "value", "value_type": "string", "value": "24h" } ] } ] }, "as": "one_day" }
                          ]
                        }
                        """.formatted(deployment)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].five_minutes").value(250))
                .andExpect(jsonPath("$.rows[0].one_day").value(100));

        // The same through SQL, grouped by the router pick.
        mockMvc.perform(post("/v1/queries/execute-sql").contentType(MediaType.APPLICATION_JSON).content(
                        "{\"sql\":\"SELECT api_key_id, selection_attempt, sum(json_extract_long(cache_creation_tokens_by_ttl, '1h')) AS one_hour"
                                + " FROM dial_usage_log WHERE deployment = '" + deployment + "' AND selection_router = 'router-a'"
                                + " GROUP BY api_key_id, selection_attempt\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].api_key_id").value("keys/platform/app-a"))
                .andExpect(jsonPath("$.rows[0].selection_attempt").value(2))
                .andExpect(jsonPath("$.rows[0].one_hour").value(300));
    }

    /**
     * A split that is not a JSON object is a coercion failure of that field alone: it is stored as {}, since ClickHouse
     * would refuse it for the JSON column, and the rest of its row and every other row of its blob land. Nothing is
     * recorded in the failure ledger.
     */
    @Test
    void nonObjectTtlSplitIsStoredAsEmptyObjectAndItsBlobIsIngested(@TempDir Path baseDir) throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String suffix = Long.toString(System.nanoTime());
        String dir = PATH_PREFIX + "/" + DateTimeFormatter.ofPattern("yyyy/MM/dd").format(today);
        String deployment = "key-selection-non-object-it-" + suffix;
        writeBlob(baseDir.resolve(BUCKET).resolve(dir + "/mixed-" + suffix + ".log.gz"), String.join("\n",
                record(today, deployment, "t-object-ttl", "", "{\"1h\":1}"),
                record(today, deployment, "t-scalar-ttl", "", "300"),
                record(today, deployment, "t-array-ttl", "", "[]")) + "\n");

        Map<String, String> failures = IngestPathsTestAccess.pollOnceBlobFailures(blobClient(baseDir), ingestor(baseDir), usageLogWriter,
                syncProperties(), pollProperties(), ledger);

        assertThat(failures).isEmpty();
        assertThat(row(deployment, "t-object-ttl")).isEqualTo("<null>|<null>|<null>|1|0");
        assertThat(queryScalar(ttlJson(deployment, "t-scalar-ttl"), "j")).isEqualTo("{}");
        assertThat(queryScalar(ttlJson(deployment, "t-array-ttl"), "j")).isEqualTo("{}");
        assertThat(queryScalar("SELECT toString(sum(total_tokens)) AS t FROM dial_usage_log FINAL WHERE deployment = '" + deployment
                + "' AND trace_id IN ('t-scalar-ttl', 't-array-ttl')", "t")).isEqualTo("22");
    }

    private void poll(Path baseDir) {
        assertThat(IngestPathsTestAccess.pollOnce(blobClient(baseDir), ingestor(baseDir), usageLogWriter, syncProperties(), pollProperties(),
                ledger)).isTrue();
    }

    private static BlobClient blobClient(Path baseDir) {
        return new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop());
    }

    private BlobIngestor ingestor(Path baseDir) {
        return new BlobIngestor(blobClient(baseDir),
                new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES), targets, flushOrder);
    }

    private static SyncProperties syncProperties() {
        return new SyncProperties("-", 0, 1000, 268435456L, SyncProperties.DEFAULT_MAX_LINE_BYTES, PATH_PREFIX,
                "yyyy/MM/dd", "'date='yyyy-MM-dd", false, List.of(), null, null, null, null);
    }

    private static PollProperties pollProperties() {
        return new PollProperties(true, "-", Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ZERO,
                Duration.ofMinutes(10), "day");
    }

    /** The key, the router pick and the 1h and 5m counts of one row, {@code |}-joined, NULL spelled out. */
    private String row(String deployment, String traceId) {
        return queryScalar("SELECT concat(ifNull(api_key_id, '<null>'), '|', ifNull(selection_router, '<null>'), '|',"
                + " ifNull(toString(selection_attempt), '<null>'), '|', toString(ifNull(cache_creation_tokens_by_ttl.`1h`.:Int64, 0)), '|',"
                + " toString(ifNull(cache_creation_tokens_by_ttl.`5m`.:Int64, 0))) AS r"
                + " FROM dial_usage_log FINAL WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'", "r");
    }

    private String uid(String deployment, String traceId) {
        return queryScalar("SELECT ifNull(api_key_uid, '<null>') AS u FROM dial_usage_log FINAL"
                + " WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'", "u");
    }

    private static String ttlJson(String deployment, String traceId) {
        return "SELECT toJSONString(cache_creation_tokens_by_ttl) AS j FROM dial_usage_log FINAL"
                + " WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'";
    }

    private static void writeBlob(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file);
                GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String record(LocalDate day, String deployment, String traceId, String fields, String ttlSplit) {
        String split = ttlSplit == null ? "" : ",\"cache_write_tokens_by_ttl\":" + ttlSplit;
        return "{\"project\":{\"id\":\"project-a\"}," + fields + "\"deployment\":\"" + deployment + "\","
                + "\"token_usage\":{\"prompt_tokens\":10,\"completion_tokens\":1,\"total_tokens\":11,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":0,\"cache_write_tokens\":500" + split + "}},"
                + "\"request\":{\"method\":\"POST\",\"uri\":\"/openai/deployments/" + deployment + "/chat/completions\","
                + "\"time\":\"" + day + "T00:00:01\"},"
                + "\"response\":{\"status\":200},\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }
}
