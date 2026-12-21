package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CSV endpoints in streaming mode ({@code query.csv.streaming=true}) over a real socket and a real ClickHouse: no
 * default or maximum limit, rows written as they are produced with no {@code Content-Length}, one slot per export, and
 * a client that goes away stopping its statement. A context of its own, because the mode cannot be asserted from the
 * default-valued one; the single slot makes saturation observable with one held export.
 *
 * <p>Requires a running Docker daemon.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CsvStreamingIntegrationTest extends AbstractClickHouseIntegrationTest {

    /** More than one group of an export (1024 rows) twice over, and more than the capped maximum of 1000. */
    private static final int MANY = 3000;

    /** Rows sharing one project, whose self-join is a result far larger than any test reads. */
    private static final int JOIN_SIDE = 20_000;

    private static final String HUGE_JOIN = "SELECT a.trace_id FROM dial_usage_log a JOIN dial_usage_log b ON a.project_id = b.project_id";

    /** The server's blocking write timeout in this context, well under ClickHouse's 30-second send timeout. */
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(5);

    @Autowired
    private Environment environment;

    @DynamicPropertySource
    static void streamingProperties(DynamicPropertyRegistry registry) {
        registry.add("query.csv.streaming", () -> "true");
        registry.add("query.csv.max-concurrent-streams", () -> "1");
        // One group of 1024 chains fits; the 1025 chains of the whole export would not.
        registry.add("query.request-body-rebuild.max-ancestors", () -> "1024");
        registry.add("server.tomcat.connection-timeout", () -> WRITE_TIMEOUT.toMillis() + "ms");
    }

    @BeforeEach
    void cleanSlate() {
        truncate();
    }

    @AfterEach
    void slotIsFreeAgain() throws Exception {
        awaitSlotFree(Duration.ofSeconds(60));
    }

    @Test
    void resultManyGroupsLongArrivesCompleteAndInOrderOnBothEndpoints() throws Exception {
        seed(MANY);

        final HttpResponse<String> sql = post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT trace_id FROM dial_usage_log ORDER BY total_tokens"));
        final HttpResponse<String> dsl = post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row",
                 "select": [{"expr": {"type": "field", "name": "trace_id"}}],
                 "sort": [{"field": "total_tokens", "dir": "asc"}]}""");

        for (final HttpResponse<String> response : List.of(sql, dsl)) {
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("content-type")).hasValue("text/csv;charset=UTF-8");
            assertThat(response.headers().firstValue("content-disposition")).hasValue("attachment; filename=\"result.csv\"");
            assertThat(response.headers().firstValue("content-length")).isEmpty();
            assertThat(records(response.body())).containsExactlyElementsOf(expectedTraces(MANY));
        }
    }

    @Test
    void emptyDslResultIsTheHeaderRecordAlone() throws Exception {
        final HttpResponse<String> response = post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row",
                 "select": [{"expr": {"type": "field", "name": "trace_id"}}, {"expr": {"type": "field", "name": "deployment"}}]}""");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("trace_id,deployment\r\n");
    }

    @Test
    void emptySqlResultIsTheHeaderRecordAlone() throws Exception {
        final HttpResponse<String> response = post("/v1/queries/execute-sql-csv", sqlBody("SELECT trace_id, deployment FROM dial_usage_log"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo("trace_id,deployment\r\n");
    }

    @Test
    void objectCellStreamsAsItsNestedDocument() throws Exception {
        // A streamed export takes its rows off the response as they arrive, not from collected records, so its read path
        // rebuilds a JSON cell on its own: the cell is the stored document in key order, never the client's flat
        // "ctx.tags" key. Parent and payload rows share the event_id and request_time the grain join matches on.
        final String at = fixtureTime("10:00:00.000");
        execute("INSERT INTO dial_usage_log (event_id, request_time, project_id, trace_id) VALUES (toUUID('"
                + eventIdFor("nested") + "'), '" + at + "', 'p1', 'nested')");
        execute("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id, core_span_id, jwt_claims) VALUES (toUUID('"
                + eventIdFor("nested") + "'), '" + at + "', 'nested', '', '{\"sub\":\"user-1\",\"ctx\":{\"tags\":[\"a\"]}}')");

        final HttpResponse<String> response = post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT \\\"dial_usage_log_payload.jwt_claims\\\" FROM dial_usage_log"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(records(response.body())).containsExactly("\"{\"\"ctx\"\":{\"\"tags\"\":[\"\"a\"\"]},\"\"sub\"\":\"\"user-1\"\"}\"");
    }

    @Test
    void limitAboveTheMaximumRunsAsWrittenWhileTheJsonTwinStillRefusesIt() throws Exception {
        seed(MANY);

        final HttpResponse<String> sql = post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT trace_id FROM dial_usage_log ORDER BY total_tokens LIMIT 1500"));
        final HttpResponse<String> dsl = post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row",
                 "select": [{"expr": {"type": "field", "name": "trace_id"}}],
                 "sort": [{"field": "total_tokens", "dir": "asc"}],
                 "page": {"type": "offset", "offset": 0, "limit": 1500, "include_total": true}}""");

        assertThat(records(sql.body())).containsExactlyElementsOf(expectedTraces(1500));
        assertThat(records(dsl.body())).containsExactlyElementsOf(expectedTraces(1500));
        assertThat(dsl.headers().firstValue("x-total-count")).as("include_total is ignored").isEmpty();
        assertThat(post("/v1/queries/execute-sql", sqlBody("SELECT trace_id FROM dial_usage_log LIMIT 1500")).statusCode())
                .isEqualTo(400);
    }

    @Test
    void requestWithNoLimitReturnsEveryRowWhileTheJsonTwinKeepsItsDefaultPage() throws Exception {
        seed(MANY);

        assertThat(records(post("/v1/queries/execute-sql-csv", sqlBody("SELECT trace_id FROM dial_usage_log")).body()))
                .hasSize(MANY);
        assertThat(records(post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row", "select": [{"expr": {"type": "field", "name": "trace_id"}}]}""")
                .body())).hasSize(MANY);
        assertThat(mapper().readTree(post("/v1/queries/execute-sql", sqlBody("SELECT trace_id FROM dial_usage_log")).body())
                .get("rows").size()).isEqualTo(100);
    }

    /** An offset with no limit renders as a bare OFFSET: every row after it, on both endpoints. */
    @Test
    void offsetWithNoLimitReturnsEveryRowAfterTheOffset() throws Exception {
        seed(MANY);

        final HttpResponse<String> sql = post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT trace_id FROM dial_usage_log ORDER BY total_tokens OFFSET 2990"));
        final HttpResponse<String> dsl = post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row",
                 "select": [{"expr": {"type": "field", "name": "trace_id"}}],
                 "sort": [{"field": "total_tokens", "dir": "asc"}],
                 "page": {"type": "offset", "offset": 2990}}""");

        final List<String> lastTen = expectedTraces(MANY).subList(2990, MANY);
        assertThat(records(sql.body())).containsExactlyElementsOf(lastTen);
        assertThat(records(dsl.body())).containsExactlyElementsOf(lastTen);
    }

    /** More rows than the shared default page of 100, so a cap left on the outermost block would show. */
    @Test
    void joinAndUnionAllStreamWithoutCap() throws Exception {
        seed(120);

        assertThat(records(post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT a.trace_id FROM dial_usage_log a JOIN dial_usage_log b ON a.project_id = b.project_id")).body()))
                .hasSize(120);
        assertThat(records(post("/v1/queries/execute-sql-csv",
                sqlBody("SELECT trace_id FROM dial_usage_log UNION ALL SELECT trace_id FROM dial_usage_log")).body()))
                .hasSize(240);
    }

    /**
     * Each group of rows read is one read for the rebuild bounds. 1025 chains, each on a root of its own, under a bound of
     * 1024 ancestors: a group of 1024 fits, so every row rebuilds, where one read of all 1025 would leave a row partial.
     */
    @Test
    void computedFieldIsCompleteOnEveryRowOfEveryGroup() throws Exception {
        final int chains = 1025;
        final String time = fixtureTime("10:00:00.000");
        final String n = "leftPad(toString(number), 12, '0')";
        execute("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id, core_span_id, request_hash, request_parent_hash,"
                + " request_ancestor_hashes, request_body) SELECT toUUID(concat('00000000-0000-4000-8000-', " + n + ")), '" + time
                + "', concat('root-', toString(number)), '', toUUID(concat('00000000-0000-4000-8001-', " + n + ")),"
                + " toUUID('00000000-0000-0000-0000-000000000000'), [],"
                + " concat('{\"messages\":[{\"content\":\"u', toString(number), '\",\"role\":\"user\"}],\"model\":\"m\"}')"
                + " FROM numbers(" + chains + ")");
        execute("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id, core_span_id, request_hash, request_parent_hash,"
                + " request_ancestor_hashes, request_body) SELECT toUUID(concat('00000000-0000-4000-8002-', " + n + ")), '" + time
                + "', concat('trace-', leftPad(toString(number), 6, '0')), '', toUUID(concat('00000000-0000-4000-8003-', " + n + ")),"
                + " toUUID(concat('00000000-0000-4000-8001-', " + n + ")), [toUUID(concat('00000000-0000-4000-8001-', " + n + "))],"
                + " concat('{\"messages\":[{\"content\":\"a', toString(number), '\",\"role\":\"assistant\"}],\"model\":\"m\"}')"
                + " FROM numbers(" + chains + ")");
        execute("INSERT INTO dial_usage_log (event_id, request_time, trace_id) SELECT toUUID(concat('00000000-0000-4000-8002-', " + n
                + ")), '" + time + "', concat('trace-', leftPad(toString(number), 6, '0')) FROM numbers(" + chains + ")");

        final List<String> records = records(post("/v1/queries/execute-sql-csv", sqlBody("SELECT trace_id,"
                + " \\\"dial_usage_log_payload.request_body_full\\\", \\\"dial_usage_log_payload.request_body_rebuild\\\""
                + " FROM dial_usage_log ORDER BY trace_id")).body());

        assertThat(records).hasSize(chains);
        for (int i = 0; i < chains; i++) {
            final String full = "{\"messages\":[{\"content\":\"u" + i + "\",\"role\":\"user\"},{\"content\":\"a" + i
                    + "\",\"role\":\"assistant\"}],\"model\":\"m\"}";
            assertThat(records.get(i)).isEqualTo(String.format("trace-%06d", i) + ",\"" + full.replace("\"", "\"\"") + "\",rebuilt");
        }
    }

    @Test
    void unknownFieldBeforeTheFirstRowIsTheErrorView() throws Exception {
        final HttpResponse<String> response = post("/v1/queries/execute-csv", """
                {"entity": "dial_usage_log", "mode": "row", "select": [{"expr": {"type": "field", "name": "no_such_field"}}]}""");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.headers().firstValue("content-type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
        assertThat(mapper().readTree(response.body()).get("error").asString()).isEqualTo("bad_request");
    }

    /**
     * With the one slot held by a running export, a valid request and one naming an unknown field are both refused with
     * 429, while a catalog statement, which takes no slot, is still answered, and a body failing bean validation and a
     * statement failing planning, both checked before the slot, are still 400; once the export ends, a request succeeds.
     * The holder keeps reading, slowly, so its export outlives this context's short write timeout.
     */
    @Test
    void heldSlotRefusesEveryOtherExportButNotCatalogStatements() throws Exception {
        seedOneProject(JOIN_SIDE);
        try (Socket holder = startExport(HUGE_JOIN, 1 << 16)) {
            readSlowly(holder);
            final HttpResponse<String> valid = post("/v1/queries/execute-sql-csv", sqlBody("SELECT trace_id FROM dial_usage_log LIMIT 1"));
            final HttpResponse<String> unknown = post("/v1/queries/execute-csv", """
                    {"entity": "dial_usage_log", "mode": "row", "select": [{"expr": {"type": "field", "name": "no_such_field"}}]}""");
            final HttpResponse<String> catalog = post("/v1/queries/execute-sql-csv",
                    sqlBody("SELECT TABLE_NAME, COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS"));
            final HttpResponse<String> noMode = post("/v1/queries/execute-csv", """
                    {"entity": "dial_usage_log", "select": [{"expr": {"type": "field", "name": "trace_id"}}]}""");
            final HttpResponse<String> unplannable = post("/v1/queries/execute-sql-csv", sqlBody("SELECT no_such_column FROM dial_usage_log"));

            for (final HttpResponse<String> refused : List.of(valid, unknown)) {
                assertThat(refused.statusCode()).isEqualTo(429);
                assertThat(mapper().readTree(refused.body()).get("error").asString()).isEqualTo("csv_stream_limit_reached");
            }
            assertThat(catalog.statusCode()).isEqualTo(200);
            assertThat(records(catalog.body())).isNotEmpty();
            for (final HttpResponse<String> invalid : List.of(noMode, unplannable)) {
                assertThat(invalid.statusCode()).isEqualTo(400);
                assertThat(mapper().readTree(invalid.body()).get("error").asString()).isEqualTo("bad_request");
            }
        }
        awaitSlotFree(Duration.ofSeconds(30));
    }

    @Test
    void clientThatClosesMidDownloadStopsItsStatementAndFreesTheSlot() throws Exception {
        seedOneProject(JOIN_SIDE);
        final Socket client = startExport(HUGE_JOIN, 1 << 16);
        assertThat(runningStreams()).as("the export's statement is running").isPositive();

        client.close();

        awaitNoRunningStream(Duration.ofSeconds(60));
        awaitSlotFree(Duration.ofSeconds(60));
    }

    /**
     * A client that stops reading without disconnecting loses its export when the server's blocking write times out:
     * Tomcat's connection timeout, 60 seconds by default, here {@link #WRITE_TIMEOUT} to keep the test short. The export's
     * statement is stopped, its slot released, and the response is never completed.
     */
    @Test
    void clientThatStopsReadingLosesItsExport() throws Exception {
        seedOneProject(JOIN_SIDE);
        try (Socket client = startExport(HUGE_JOIN, 4096)) {
            final long stalled = System.nanoTime();

            awaitSlotFree(Duration.ofSeconds(60));
            final Duration released = Duration.ofNanos(System.nanoTime() - stalled);
            awaitNoRunningStream(Duration.ofSeconds(60));

            // No upper bound beyond the wait above. The lower one shows the export was not ended before the write timeout.
            assertThat(released).as("released after %s", released).isGreaterThanOrEqualTo(WRITE_TIMEOUT.minusSeconds(1));
            assertThat(endsComplete(client.getInputStream())).as("the chunked response ended with its final chunk").isFalse();
        }
    }

    // -------------------------------------------------------------- helpers

    private void seed(int rows) {
        execute("INSERT INTO dial_usage_log (event_id, request_time, project_id, trace_id, total_tokens) SELECT"
                + " toUUID(concat('00000000-0000-4000-8000-', leftPad(toString(number), 12, '0'))), '" + fixtureTime("10:00:00.000")
                + "', concat('p', toString(number)), concat('t', leftPad(toString(number), 7, '0')), number FROM numbers(" + rows + ")");
    }

    private void seedOneProject(int rows) {
        execute("INSERT INTO dial_usage_log (event_id, request_time, project_id, trace_id, total_tokens) SELECT"
                + " toUUID(concat('00000000-0000-4000-8000-', leftPad(toString(number), 12, '0'))), '" + fixtureTime("10:00:00.000")
                + "', 'p', concat('t', leftPad(toString(number), 7, '0')), number FROM numbers(" + rows + ")");
    }

    private static List<String> expectedTraces(int rows) {
        final List<String> traces = new ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            traces.add(String.format("t%07d", i));
        }
        return traces;
    }

    /** The records after the header; every record ends with CRLF. */
    private static List<String> records(String csv) {
        assertThat(csv).endsWith("\r\n");
        final List<String> lines = Arrays.asList(csv.split("\r\n", -1));
        return lines.subList(1, lines.size() - 1);
    }

    private static String sqlBody(String sql) {
        return "{\"sql\": \"" + sql + "\"}";
    }

    private static JsonMapper mapper() {
        return new JsonMapperConfiguration().jsonMapper();
    }

    /** A client per request: a pooled connection could outlive the short idle timeout this context gives the server. */
    private HttpResponse<String> post(String path, String body) throws Exception {
        try (HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port() + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private int port() {
        return environment.getRequiredProperty("local.server.port", Integer.class);
    }

    /**
     * Posts {@code sql} to {@code execute-sql-csv} on a raw socket with a receive buffer of {@code receiveBuffer} bytes and
     * returns once the status line and the first bytes of the body arrived, so the export holds its slot.
     */
    private Socket startExport(String sql, int receiveBuffer) throws IOException {
        final Socket socket = new Socket();
        socket.setReceiveBufferSize(receiveBuffer);
        socket.connect(new InetSocketAddress("localhost", port()));
        socket.setSoTimeout((int) Duration.ofSeconds(60).toMillis());
        final byte[] body = sqlBody(sql).getBytes(StandardCharsets.UTF_8);
        final OutputStream out = socket.getOutputStream();
        out.write(("POST /v1/queries/execute-sql-csv HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
        final InputStream in = socket.getInputStream();
        final ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.US_ASCII).contains("\r\n\r\n") || head.size() < 1024) {
            final int b = in.read();
            assertThat(b).as("the export ended before its first records: %s", head).isNotNegative();
            head.write(b);
        }
        assertThat(head.toString(StandardCharsets.US_ASCII)).startsWith("HTTP/1.1 200");
        return socket;
    }

    /** Reads {@code socket} slowly on a thread of its own until it closes, so its export neither ends nor hits the write timeout. */
    private static void readSlowly(Socket socket) {
        final Thread reader = new Thread(() -> {
            final byte[] buffer = new byte[8192];
            try {
                final InputStream in = socket.getInputStream();
                while (in.read(buffer) >= 0) {
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException expected) {
                // The test closed the socket.
            }
        }, "csv-slot-holder");
        reader.setDaemon(true);
        reader.start();
    }

    /** Reads {@code in} to its end and answers whether the chunked body ended with its final, empty chunk. */
    private static boolean endsComplete(InputStream in) {
        final byte[] tail = new byte[5];
        int filled = 0;
        try {
            int b;
            while ((b = in.read()) >= 0) {
                if (filled == tail.length) {
                    System.arraycopy(tail, 1, tail, 0, tail.length - 1);
                    filled--;
                }
                tail[filled++] = (byte) b;
            }
        } catch (SocketTimeoutException open) {
            throw new AssertionError("the connection is still open", open);
        } catch (IOException ended) {
            return false;
        }
        return "0\r\n\r\n".equals(new String(tail, 0, filled, StandardCharsets.US_ASCII));
    }

    /** Waits until a request can take the export slot, proving the previous export released it. */
    private void awaitSlotFree(Duration within) throws Exception {
        final long deadline = System.nanoTime() + within.toNanos();
        while (true) {
            final int status = post("/v1/queries/execute-sql-csv", sqlBody("SELECT trace_id FROM dial_usage_log LIMIT 1")).statusCode();
            if (status == 200) {
                return;
            }
            assertThat(status).isEqualTo(429);
            assertThat(System.nanoTime() - deadline).as("the slot is still held after %s", within).isNegative();
            Thread.sleep(200);
        }
    }

    private long runningStreams() {
        return Long.parseLong(queryScalar("SELECT count() AS n FROM system.processes WHERE query_id LIKE 'adas-query-stream-%'", "n"));
    }

    private void awaitNoRunningStream(Duration within) throws InterruptedException {
        final long deadline = System.nanoTime() + within.toNanos();
        while (runningStreams() > 0) {
            assertThat(System.nanoTime() - deadline).as("a streamed statement still runs after %s", within).isNegative();
            Thread.sleep(100);
        }
    }
}
