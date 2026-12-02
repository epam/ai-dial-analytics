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
 * The producer's root deployment end to end: a gzip blob read by the poller, mapped by the shipped mapping and
 * written to the real {@code dial_usage_log}, whose {@code root_deployment} column comes from {@code V19}. A model
 * reached through an alias and a router, and a call an interceptor makes, keep the root the producer reported; a
 * record without one reads NULL, not the first entry of its call path.
 */
class RootDeploymentIngestIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String BUCKET = "logs";
    private static final String PATH_PREFIX = "root-deployment-it";

    @Autowired
    private ClickHouseIngestLedger ledger;
    @Autowired
    private UsageLogWriter usageLogWriter;
    @Autowired
    private List<SyncTarget> targets;
    @Autowired
    private IngestFlushOrder flushOrder;

    @Test
    void reportedRootDeploymentLandsAsReportedAndAbsenceReadsNull(@TempDir Path baseDir) throws Exception {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        String suffix = Long.toString(System.nanoTime());
        String key = PATH_PREFIX + "/" + DateTimeFormatter.ofPattern("yyyy/MM/dd").format(today) + "/roots-"
                + suffix + ".log.gz";
        String deployment = "root-it-" + suffix;
        writeBlob(baseDir.resolve(BUCKET).resolve(key), String.join("\n",
                record(today, deployment, "t-alias", "\"parent_deployment\":\"channel\",\"root_deployment\":\"tier\","
                        + "\"execution_path\":[\"tier\",\"r1\",\"channel\",\"" + deployment + "\"],"),
                record(today, deployment, "t-interceptor", "\"parent_deployment\":\"i1\",\"root_deployment\":\"m\","
                        + "\"execution_path\":[\"i1\",\"i1\",\"" + deployment + "\"],"),
                record(today, deployment, "t-none", "\"execution_path\":[\"i1\",\"" + deployment + "\"],")) + "\n");

        BlobClient blobClient = new BlobClient(new BlobProperties("filesystem", null, null, BUCKET, null,
                Map.of("jclouds.filesystem.basedir", baseDir.toString())), TestBlobSpans.noop());
        SyncProperties syncProps = new SyncProperties("-", 0, 1000, 268435456L, SyncProperties.DEFAULT_MAX_LINE_BYTES, PATH_PREFIX,
                "yyyy/MM/dd", "'date='yyyy-MM-dd", false, List.of(), null, null, null, null);
        BlobIngestor ingestor = new BlobIngestor(blobClient,
                new LogParser(JsonMapper.builder().build(), SyncProperties.DEFAULT_MAX_LINE_BYTES), targets, flushOrder);
        PollProperties pollProps = new PollProperties(true, "-", Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ZERO,
                Duration.ofMinutes(10), "day");

        assertThat(IngestPathsTestAccess.pollOnce(blobClient, ingestor, usageLogWriter, syncProps, pollProps, ledger)).isTrue();

        assertThat(root(deployment, "t-alias")).isEqualTo("tier");
        // The interceptor's own call: the root is a value its execution_path does not contain.
        assertThat(root(deployment, "t-interceptor")).isEqualTo("m");
        // No root reported: NULL, not the interceptor the path starts with.
        assertThat(root(deployment, "t-none")).isEqualTo("<null>");
    }

    /** {@code root_deployment} of one row, NULL spelled out. */
    private String root(String deployment, String traceId) {
        return queryScalar("SELECT ifNull(root_deployment, '<null>') AS r FROM dial_usage_log FINAL WHERE deployment = '"
                + deployment + "' AND trace_id = '" + traceId + "'", "r");
    }

    private static void writeBlob(Path file, String content) throws Exception {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file);
                GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String record(LocalDate day, String deployment, String traceId, String chainFields) {
        return "{\"project\":{\"id\":\"project-a\"}," + chainFields + "\"deployment\":\"" + deployment + "\","
                + "\"request\":{\"method\":\"POST\",\"uri\":\"/openai/deployments/" + deployment + "/chat/completions\","
                + "\"time\":\"" + day + "T00:00:01\"},"
                + "\"response\":{\"status\":200},\"trace\":{\"trace_id\":\"" + traceId + "\",\"core_span_id\":\"s1\"}}";
    }
}
