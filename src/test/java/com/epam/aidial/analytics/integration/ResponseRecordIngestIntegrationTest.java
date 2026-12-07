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

/**
 * Two shapes of producer record end to end: a gzip blob read by the poller, mapped by the shipped mapping and written to
 * the real {@code dial_usage_log}. The upstream id lands in {@code response_upstream_id} (V20) next to the upstream uri,
 * a record the producer writes for a failed request, which omits the deployment and the tokens, is stored through
 * the fallbacks instead of being dropped, and the producer's {@code mcp} object fills the four {@code mcp_*} columns (V21),
 * secured rows without bodies included.
 */
class ResponseRecordIngestIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String BUCKET = "logs";

    @Autowired
    private ClickHouseIngestLedger ledger;
    @Autowired
    private UsageLogWriter usageLogWriter;
    @Autowired
    private List<SyncTarget> targets;
    @Autowired
    private IngestFlushOrder flushOrder;

    @Test
    void reportedUpstreamIdLandsNextToTheUriAndAbsenceReadsNull(@TempDir Path baseDir) throws Exception {
        String suffix = Long.toString(System.nanoTime());
        String deployment = "upstream-it-" + suffix;
        ingest(baseDir, "upstream-it", suffix, String.join("\n",
                record(deployment, "t-both", "200", "\"upstream_uri\":\"http://up-a/v1\",\"upstream_id\":\"a\","),
                record(deployment, "t-id-only", "200", "\"upstream_id\":\"Region-1/Primary\","),
                record(deployment, "t-uri-only", "200", "\"upstream_uri\":\"http://up-b/v1\","),
                record(deployment, "t-neither", "200", ""),
                record(deployment, "t-blank", "200", "\"upstream_id\":\"\",")));

        assertThat(upstream(deployment, "t-both")).isEqualTo("http://up-a/v1|a");
        // An upstream with no endpoint is told apart by its id alone.
        assertThat(upstream(deployment, "t-id-only")).isEqualTo("<null>|Region-1/Primary");
        assertThat(upstream(deployment, "t-uri-only")).isEqualTo("http://up-b/v1|<null>");
        // A model without upstreams, a router's own row, a feature call: neither field.
        assertThat(upstream(deployment, "t-neither")).isEqualTo("<null>|<null>");
        assertThat(upstream(deployment, "t-blank")).isEqualTo("<null>|<null>");
    }

    @Test
    void recordsOfFailedRequestsAreStoredThroughTheFallbacks(@TempDir Path baseDir) throws Exception {
        String suffix = Long.toString(System.nanoTime());
        String deployment = "failed-it-" + suffix;
        // Core answered 403 before it resolved the deployment: no deployment, execution_path or token_usage.
        String refused = "{\"project\":{\"id\":\"p\"},\"user\":{\"id\":\"u\"},"
                + "\"request\":{\"method\":\"POST\",\"uri\":\"/openai/deployments/missing/chat/completions\","
                + "\"time\":\"" + today() + "T00:00:01\"},"
                + "\"response\":{\"status\":\"403\"},\"trace\":{\"trace_id\":\"t-refused-" + suffix + "\",\"core_span_id\":\"s1\"}}";
        String exhausted = failedRecord(deployment, "t-exhausted", "503", "");
        // A stream that broke after its headers keeps the 200 and has no tokens.
        String broken = failedRecord(deployment, "t-broken", "200", "");
        // An enforce-mode refusal by spending limits.
        String overBudget = failedRecord(deployment, "t-budget", "429",
                "\"spending_limits\":{\"mode\":\"enforce\",\"cost_object\":\"p\",\"outcome\":\"exhausted\"},");
        // A record of an answered request, to show the two kinds side by side.
        String answered = record(deployment, "t-answered", "200", "")
                .replace("\"deployment\"", "\"token_usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8},\"deployment\"");
        ingest(baseDir, "failed-it", suffix, String.join("\n", refused, exhausted, broken, overBudget, answered));

        assertThat(failedRow("t-refused-" + suffix)).isEqualTo("403|0||0|<null>|<null>");
        assertThat(failedRowByDeployment(deployment, "t-exhausted")).isEqualTo("503|0|" + deployment + "|0|<null>|<null>");
        assertThat(failedRowByDeployment(deployment, "t-broken")).isEqualTo("200|1|" + deployment + "|0|<null>|<null>");
        assertThat(failedRowByDeployment(deployment, "t-budget")).isEqualTo("429|0|" + deployment + "|0|enforce|exhausted");
        assertThat(failedRowByDeployment(deployment, "t-answered")).isEqualTo("200|1|" + deployment + "|8|<null>|<null>");
    }

    @Test
    void failedRateCallIsNotRating(@TempDir Path baseDir) throws Exception {
        String suffix = Long.toString(System.nanoTime());
        String deployment = "rate-it-" + suffix;
        ingest(baseDir, "rate-it", suffix, String.join("\n",
                rateCall(deployment, "t-rated-" + suffix, "200"),
                rateCall(deployment, "t-failed-" + suffix, "500"),
                rateCall(deployment, "t-refused-" + suffix, "404")));

        // Only the answered call is a rating; all three calls are rows of dial_usage_log with the status they got.
        assertThat(queryScalar("SELECT count() AS n FROM rate_analytics FINAL WHERE deployment = '" + deployment + "'", "n"))
                .isEqualTo("1");
        assertThat(queryScalar("SELECT response_id AS r FROM rate_analytics FINAL WHERE deployment = '" + deployment + "'", "r"))
                .isEqualTo("resp-t-rated-" + suffix);
        assertThat(queryScalar("SELECT arrayStringConcat(arraySort(groupArray(toString(response_status))), ',') AS s"
                + " FROM dial_usage_log FINAL WHERE deployment = '" + deployment + "'", "s")).isEqualTo("200,404,500");
    }

    @Test
    void reportedMcpCallFillsTheMcpColumnsAndOlderRecordsFallBackToTheBody(@TempDir Path baseDir) throws Exception {
        String suffix = Long.toString(System.nanoTime());
        String deployment = "mcp-it-" + suffix;
        String body = "\"body\":\"{\\\"method\\\":\\\"tools/call\\\",\\\"params\\\":{\\\"name\\\":\\\"search\\\"}}\",";
        ingest(baseDir, "mcp-it", suffix, String.join("\n",
                // A secured tool call: the mcp object and no bodies.
                mcpRecord(deployment, "t-secured", "200", "", "{\"method\":\"tools/call\",\"tool\":\"search\",\"outcome\":\"success\"}"),
                // A JSON-RPC error answered 200.
                mcpRecord(deployment, "t-error", "200", body,
                        "{\"method\":\"tools/call\",\"tool\":\"search\",\"outcome\":\"error\",\"error_code\":-32602}"),
                // The origin answered 500: no outcome.
                mcpRecord(deployment, "t-refused", "500", body, "{\"method\":\"tools/call\",\"tool\":\"search\"}"),
                // A producer predating the object: from the request body, and no outcome.
                mcpRecord(deployment, "t-older", "200", body, null),
                // Not an MCP call.
                record(deployment, "t-chat", "200", "")));

        assertThat(mcp(deployment, "t-secured")).isEqualTo("tools/call|search|success|<null>|1");
        assertThat(mcp(deployment, "t-error")).isEqualTo("tools/call|search|error|-32602|1");
        assertThat(mcp(deployment, "t-refused")).isEqualTo("tools/call|search|<null>|<null>|0");
        assertThat(mcp(deployment, "t-older")).isEqualTo("tools/call|search|<null>|<null>|1");
        assertThat(mcp(deployment, "t-chat")).isEqualTo("||<null>|<null>|1");
    }

    /** The four {@code mcp_*} columns and {@code success} of one row, {@code |}-joined, NULL spelled out. */
    private String mcp(String deployment, String traceId) {
        return queryScalar("SELECT concat(mcp_method, '|', mcp_tool_call_name, '|', ifNull(mcp_outcome, '<null>'), '|',"
                + " ifNull(toString(mcp_error_code), '<null>'), '|', toString(toUInt8(success))) AS m"
                + " FROM dial_usage_log FINAL WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'", "m");
    }

    /** An MCP pass of toolset {@code deployment}; {@code requestFields} go first in {@code request}, {@code mcp} is the object or null. */
    private static String mcpRecord(String deployment, String traceId, String status, String requestFields, String mcp) {
        return "{\"project\":{\"id\":\"p\"},\"user\":{\"id\":\"u\"},\"deployment\":\"" + deployment + "\","
                + "\"request\":{" + requestFields + "\"method\":\"POST\",\"uri\":\"/v1/toolset/" + deployment + "/mcp\","
                + "\"time\":\"" + today() + "T00:00:01\"},"
                + "\"response\":{\"status\":\"" + status + "\"},"
                + (mcp == null ? "" : "\"mcp\":" + mcp + ",")
                + "\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }

    /** {@code response_upstream_uri} and {@code response_upstream_id} of one row, {@code |}-joined, NULL spelled out. */
    private String upstream(String deployment, String traceId) {
        return queryScalar("SELECT concat(ifNull(response_upstream_uri, '<null>'), '|', ifNull(response_upstream_id, '<null>')) AS u"
                + " FROM dial_usage_log FINAL WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'", "u");
    }

    private String failedRow(String traceId) {
        return queryScalar(failedSelect() + " WHERE trace_id = '" + traceId + "'", "f");
    }

    private String failedRowByDeployment(String deployment, String traceId) {
        return queryScalar(failedSelect() + " WHERE deployment = '" + deployment + "' AND trace_id = '" + traceId + "'", "f");
    }

    /** Status, success, deployment, total tokens (NULL as 0), budget mode and outcome of one row, {@code |}-joined. */
    private static String failedSelect() {
        return "SELECT concat(toString(response_status), '|', toString(toUInt8(success)), '|', deployment, '|', toString(ifNull(total_tokens, 0)), '|',"
                + " ifNull(spending_limits_mode, '<null>'), '|', ifNull(budget_outcome, '<null>')) AS f FROM dial_usage_log FINAL";
    }

    private void ingest(Path baseDir, String pathPrefix, String suffix, String records) throws Exception {
        LocalDate today = today();
        String key = pathPrefix + "/" + DateTimeFormatter.ofPattern("yyyy/MM/dd").format(today) + "/records-" + suffix + ".log.gz";
        writeBlob(baseDir.resolve(BUCKET).resolve(key), records + "\n");

        BlobClient blobClient = new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop());
        SyncProperties syncProps = new SyncProperties("-", 0, 1000, 268435456L, SyncProperties.DEFAULT_MAX_LINE_BYTES, pathPrefix,
                "yyyy/MM/dd", "'date='yyyy-MM-dd", false, List.of(), null, null, null, null);
        BlobIngestor ingestor = new BlobIngestor(blobClient,
                new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES), targets, flushOrder);
        PollProperties pollProps = new PollProperties(true, "-", Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ZERO,
                Duration.ofMinutes(10), "day");
        assertThat(IngestPathsTestAccess.pollOnce(blobClient, ingestor, usageLogWriter, syncProps, pollProps, ledger)).isTrue();
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static void writeBlob(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file);
                GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** A record of a pass that resolved its deployment; {@code responseFields} go first in the {@code response} object. */
    private static String record(String deployment, String traceId, String status, String responseFields) {
        return "{\"project\":{\"id\":\"p\"},\"user\":{\"id\":\"u\"},\"deployment\":\"" + deployment + "\","
                + "\"request\":{\"method\":\"POST\",\"uri\":\"/openai/deployments/" + deployment + "/chat/completions\","
                + "\"time\":\"" + today() + "T00:00:01\"},"
                + "\"response\":{" + responseFields + "\"status\":\"" + status + "\"},"
                + "\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }

    /** A POST to the deployment's rate endpoint whose body carries a rating, answered with {@code status}. */
    private static String rateCall(String deployment, String traceId, String status) {
        return "{\"project\":{\"id\":\"p\"},\"user\":{\"id\":\"u\"},\"deployment\":\"" + deployment + "\","
                + "\"request\":{\"method\":\"POST\",\"uri\":\"/openai/deployments/" + deployment + "/rate\","
                + "\"time\":\"" + today() + "T00:00:01\","
                + "\"body\":\"{\\\"rate\\\":1,\\\"responseId\\\":\\\"resp-" + traceId + "\\\"}\"},"
                + "\"response\":{\"status\":\"" + status + "\"},"
                + "\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }

    /** A record of a failed pass: {@code topFields} sit after {@code project}, and there is no {@code token_usage}. */
    private static String failedRecord(String deployment, String traceId, String status, String topFields) {
        return record(deployment, traceId, status, "").replace("\"user\"", topFields + "\"user\"");
    }
}
