package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.web.flight.FlightSqlServerLifecycle;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.FlightInfo;
import org.apache.arrow.flight.FlightStream;
import org.apache.arrow.flight.Location;
import org.apache.arrow.flight.sql.FlightSqlClient;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.util.Text;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Flight transport in streaming mode ({@code flight.max-rows=-1}): no row cap, the outermost block's page as the
 * statement stated it, and rows sent as ClickHouse produces them, a group of {@code flight.batch-rows} at a time.
 *
 * <p>The tiny batch size is the point: it makes a seven-row fixture span four record batches, so "streamed in
 * groups" is observable without a large result. Like {@link FlightRowCapIntegrationTest} this costs a Spring context
 * of its own, because the mode cannot be asserted from the default-valued one.
 */
class FlightStreamingIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final int BATCH_ROWS = 2;

    @Autowired
    private FlightSqlServerLifecycle lifecycle;

    private BufferAllocator clientAllocator;
    private FlightSqlClient sqlClient;

    @DynamicPropertySource
    static void flightProperties(DynamicPropertyRegistry registry) {
        registry.add("flight.enabled", () -> "true");
        registry.add("flight.port", () -> "0");
        registry.add("flight.max-rows", () -> "-1");
        registry.add("flight.batch-rows", () -> String.valueOf(BATCH_ROWS));
        // Two distinct ancestors per read: one group of two chains fits, the whole three-chain statement would not.
        registry.add("query.request-body-rebuild.max-ancestors", () -> "2");
    }

    @BeforeEach
    void openClientAndCleanSlate() {
        truncate();
        clientAllocator = new RootAllocator();
        sqlClient = new FlightSqlClient(FlightClient.builder(
                clientAllocator, Location.forGrpcInsecure("localhost", lifecycle.boundPort())).build());
    }

    @AfterEach
    void closeClient() throws Exception {
        sqlClient.close();
        clientAllocator.close();
    }

    @Test
    void everyRowStreamsInBatchesOfTheConfiguredSize() {
        seed(7);

        final Streamed streamed = stream("SELECT project_id FROM dial_usage_log ORDER BY project_id");

        assertThat(streamed.rows()).hasSize(7);
        assertThat(streamed.batchSizes()).containsExactly(2, 2, 2, 1);
    }

    @Test
    void explicitLimitAndOffsetRunAsWritten() {
        seed(7);

        assertThat(stream("SELECT project_id FROM dial_usage_log ORDER BY project_id LIMIT 1000001 OFFSET 2").rows())
                .hasSize(5);
        assertThat(stream("SELECT project_id FROM dial_usage_log ORDER BY project_id LIMIT 3").rows()).hasSize(3);
    }

    /**
     * A heavy projection with no {@code LIMIT} is not late-materialized, so nothing may cut it at the default page —
     * neither the outer block nor a page block of 100 keys.
     */
    @Test
    void heavyProjectionWithoutLimitIsNotCutAtTheDefaultPage() {
        final String time = fixtureTime("10:00:00.000");
        final String eventId = "toUUID(concat('00000000-0000-4000-8000-', leftPad(toString(number), 12, '0')))";
        execute("INSERT INTO dial_usage_log (event_id, request_time, trace_id) SELECT " + eventId + ", '" + time
                + "', concat('trace-', toString(number)) FROM numbers(150)");
        execute("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id, core_span_id, request_body) SELECT "
                + eventId + ", '" + time + "', concat('trace-', toString(number)), '', concat('{\"n\":', toString(number), '}')"
                + " FROM numbers(150)");

        final List<Map<String, Object>> rows =
                stream("SELECT trace_id, \"dial_usage_log_payload.request_body\" FROM dial_usage_log").rows();

        assertThat(rows).hasSize(150);
        assertThat(rows).allSatisfy(row -> assertThat(row.get("dial_usage_log_payload.request_body")).isNotNull());
    }

    /** More rows than the shared default page of 100, so a cap left on the outermost block would show. */
    @Test
    void joinAndSetOperationStreamWithoutCap() {
        seed(120);

        assertThat(stream("SELECT a.project_id FROM dial_usage_log a JOIN dial_usage_log b ON a.project_id = b.project_id")
                .rows()).hasSize(120);
        assertThat(stream("SELECT project_id FROM dial_usage_log UNION ALL SELECT project_id FROM dial_usage_log").rows())
                .hasSize(240);
    }

    /**
     * Each group of rows read is one read for the rebuild bounds. Three chains, each on its own root, under a bound of two
     * ancestors: a group of two fits, so every row rebuilds — completing the statement in one read would need three, and
     * leave a row {@code partial}.
     */
    @Test
    void computedFieldIsCompletedOnEveryRowUnderBoundsOfItsOwnGroup() {
        final String time = fixtureTime("10:00:00.000");
        final StringBuilder payload = new StringBuilder("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id,"
                + " core_span_id, request_hash, request_parent_hash, request_ancestor_hashes, request_body) VALUES");
        final StringBuilder parents = new StringBuilder("INSERT INTO dial_usage_log (event_id, request_time, trace_id) VALUES");
        for (int i = 1; i <= 3; i++) {
            final String root = "00000000-0000-4000-8000-00000000020" + i;
            final String child = "00000000-0000-4000-8000-00000000030" + i;
            final String trace = "trace-000" + i;
            payload.append(i == 1 ? " " : ", ")
                    .append("(toUUID('").append(eventIdFor("root-" + i)).append("'), '").append(time).append("', 'root-").append(i)
                    .append("', '', toUUID('").append(root).append("'), toUUID('00000000-0000-0000-0000-000000000000'), [],")
                    .append(" '{\"messages\":[{\"content\":\"u").append(i).append("\",\"role\":\"user\"}],\"model\":\"m\"}'), ")
                    .append("(toUUID('").append(eventIdFor(trace)).append("'), '").append(time).append("', '").append(trace)
                    .append("', '', toUUID('").append(child).append("'), toUUID('").append(root).append("'), [toUUID('").append(root)
                    .append("')], '{\"messages\":[{\"content\":\"a").append(i).append("\",\"role\":\"assistant\"}],\"model\":\"m\"}')");
            parents.append(i == 1 ? " " : ", ").append("(toUUID('").append(eventIdFor(trace)).append("'), '").append(time)
                    .append("', '").append(trace).append("')");
        }
        execute(payload.toString());
        execute(parents.toString());

        final Streamed streamed = stream("SELECT trace_id, \"dial_usage_log_payload.request_body_full\","
                + " \"dial_usage_log_payload.request_body_rebuild\" FROM dial_usage_log ORDER BY trace_id");

        assertThat(streamed.batchSizes()).containsExactly(2, 1);
        assertThat(streamed.rows()).extracting(row -> row.get("dial_usage_log_payload.request_body_rebuild"))
                .containsOnly("rebuilt");
        assertThat(streamed.rows().getFirst().get("dial_usage_log_payload.request_body_full"))
                .isEqualTo("{\"messages\":[{\"content\":\"u1\",\"role\":\"user\"},{\"content\":\"a1\",\"role\":\"assistant\"}],"
                        + "\"model\":\"m\"}");
    }

    @Test
    void catalogStatementStillStreams() {
        assertThat(stream("SELECT TABLE_NAME, COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS").rows()).isNotEmpty();
    }

    @Test
    void restKeepsTheSharedDefaultPage() throws Exception {
        final String time = fixtureTime("10:00:00.000");
        execute("INSERT INTO dial_usage_log (request_time, trace_id) SELECT '" + time + "', toString(number) FROM numbers(150)");

        mockMvc.perform(post("/v1/queries/execute-sql").contentType(APPLICATION_JSON).content("""
                        {"sql": "SELECT trace_id FROM dial_usage_log"}
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows", hasSize(100)));
    }

    // -------------------------------------------------------------- helpers

    private record Streamed(List<Map<String, Object>> rows, List<Integer> batchSizes) {}

    private void seed(int rowCount) {
        final var fixture = fixture();
        for (int i = 0; i < rowCount; i++) {
            fixture.row("chat", String.format("p%03d", i), i);
        }
        fixture.insert();
    }

    private Streamed stream(String sql) {
        final FlightInfo info = sqlClient.execute(sql);
        try (FlightStream stream = sqlClient.getStream(info.getEndpoints().getFirst().getTicket())) {
            final List<Map<String, Object>> rows = new ArrayList<>();
            final List<Integer> sizes = new ArrayList<>();
            while (stream.next()) {
                sizes.add(stream.getRoot().getRowCount());
                rows.addAll(rows(stream.getRoot()));
            }
            return new Streamed(rows, sizes);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static List<Map<String, Object>> rows(VectorSchemaRoot root) {
        final List<Map<String, Object>> rows = new ArrayList<>(root.getRowCount());
        for (int i = 0; i < root.getRowCount(); i++) {
            final Map<String, Object> row = new LinkedHashMap<>();
            for (final FieldVector vector : root.getFieldVectors()) {
                final Object value = vector.isNull(i) ? null : vector.getObject(i);
                row.put(vector.getName(), value instanceof Text text ? text.toString() : value);
            }
            rows.add(row);
        }
        return rows;
    }
}
