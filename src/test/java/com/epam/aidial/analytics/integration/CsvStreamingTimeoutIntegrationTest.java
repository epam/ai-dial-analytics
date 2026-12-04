package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A streamed CSV export that reaches its ceiling ({@code query.csv.stream-timeout}, one second here), over a real socket
 * and a real ClickHouse. Before the first row the refusal is still the {@code ErrorView}; after it, the response is ended
 * incomplete — the client's read fails, and nothing but rows reached it. MockMvc could show neither: it buffers the
 * response and has no connection to break.
 *
 * <p>Requires a running Docker daemon.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CsvStreamingTimeoutIntegrationTest extends AbstractClickHouseIntegrationTest {

    /**
     * Rows sharing one project: their self-join streams its first rows at once and runs far past one second, and an
     * aggregate over it computes for longer than that before its one row.
     */
    private static final int JOIN_SIDE = 50_000;

    private static final String JOIN = " FROM dial_usage_log a JOIN dial_usage_log b ON a.project_id = b.project_id";

    /** A record of the join's output: the header, or a trace id as seeded. */
    private static final Pattern RECORD = Pattern.compile("trace_id|t\\d{7}");

    @Autowired
    private Environment environment;

    @DynamicPropertySource
    static void streamingProperties(DynamicPropertyRegistry registry) {
        registry.add("query.csv.streaming", () -> "true");
        registry.add("query.csv.stream-timeout", () -> "1s");
        registry.add("query.csv.max-concurrent-streams", () -> "1");
    }

    @BeforeEach
    void seed() {
        truncate();
        execute("INSERT INTO dial_usage_log (event_id, request_time, project_id, trace_id) SELECT"
                + " toUUID(concat('00000000-0000-4000-8000-', leftPad(toString(number), 12, '0'))), '" + fixtureTime("10:00:00.000")
                + "', 'p', concat('t', leftPad(toString(number), 7, '0')) FROM numbers(" + JOIN_SIDE + ")");
    }

    @Test
    void failureAfterTheFirstRowLeavesTheTransferIncompleteWithNothingAppended() throws Exception {
        try (HttpClient http = client()) {
            final HttpResponse<InputStream> response = http.send(request("SELECT a.trace_id" + JOIN), HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("content-type")).hasValue("text/csv;charset=UTF-8");

            final Received received = new Received();
            assertThatThrownBy(() -> received.readAll(response.body()))
                    .as("the read of a response ended incomplete fails rather than ending cleanly")
                    .isInstanceOf(IOException.class);

            assertThat(received.records).as("records before the failure").isGreaterThan(1);
            assertThat(received.partial).as("an unterminated tail is a prefix of a record").matches("(t\\d{0,7})?");
        }
        assertSlotFree();
    }

    @Test
    void ceilingReachedBeforeTheFirstRowIsTheErrorViewNamingTheCsvTimeout() throws Exception {
        try (HttpClient http = client()) {
            final HttpResponse<String> response = http.send(request("SELECT max(concat(a.trace_id, b.trace_id)) AS m" + JOIN), HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(422);
            assertThat(response.headers().firstValue("content-type")).hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
            final JsonNode error = new JsonMapperConfiguration().jsonMapper().readTree(response.body());
            assertThat(error.get("error").asString()).isEqualTo("query_budget_exceeded");
            assertThat(error.get("message").asString()).contains("query.csv.stream-timeout").doesNotContain("flight.stream-timeout");
        }
        assertSlotFree();
    }

    // -------------------------------------------------------------- helpers

    /**
     * Reads a CSV body line by line, holding no more than one line, and fails the test on any complete line that is not a
     * record the statement produced, so an appended {@code ErrorView} or error page could not go unseen.
     */
    private static final class Received {

        private final StringBuilder line = new StringBuilder();
        private long records;
        private String partial = "";

        void readAll(InputStream body) throws IOException {
            final byte[] buffer = new byte[8192];
            int read;
            while ((read = body.read(buffer)) >= 0) {
                for (int i = 0; i < read; i++) {
                    accept((char) buffer[i]);
                }
                partial = line.toString();
            }
            partial = line.toString();
        }

        private void accept(char c) {
            if (c != '\n') {
                line.append(c);
                return;
            }
            assertThat(line).as("a CRLF line end").endsWith("\r");
            line.setLength(line.length() - 1);
            assertThat(line.toString()).as("record %s", records).matches(RECORD);
            records++;
            line.setLength(0);
        }
    }

    private void assertSlotFree() throws Exception {
        try (HttpClient http = client()) {
            assertThat(http.send(request("SELECT trace_id FROM dial_usage_log LIMIT 1"), HttpResponse.BodyHandlers.ofString()).statusCode())
                    .as("the export's slot was released").isEqualTo(200);
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    private HttpRequest request(String sql) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port", Integer.class)
                        + "/v1/queries/execute-sql-csv"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"sql\": \"" + sql + "\"}", StandardCharsets.UTF_8)).build();
    }
}
