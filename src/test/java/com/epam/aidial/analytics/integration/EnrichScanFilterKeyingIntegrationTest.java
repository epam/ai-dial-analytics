package com.epam.aidial.analytics.integration;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A row-grain enrich pipeline whose filter mixes a source-column time bound with an enrichment-column condition:
 * the scan and the preview key the enrichment join on the time bound, the filter's one source-only conjunct, so a
 * read with no lower cursor bound (a first scan with no cursor, a preview with no {@code from}) no longer joins the
 * enrichment over the source's whole history. The rows, the cursor and {@code has_more} are those of the same filter
 * over an unkeyed join, which the test computes with its own statement.
 *
 * <p>The source spans two days, a week apart, so the time bound has rows on both sides of it; {@code _ingested_at} is
 * past-dated with the safety lag off, as in the scan tests. Requires Docker.
 */
@TestPropertySource(properties = {AbstractClickHouseIntegrationTest.SCAN_SAFETY_LAG_OFF,
        AbstractClickHouseIntegrationTest.GROUP_FETCH_MAX_BYTES_4KB,
        AbstractClickHouseIntegrationTest.AGGREGATE_WINDOW_LIMIT_3,
        AbstractClickHouseIntegrationTest.AGGREGATE_PREVIEW_MEMORY_1KB,
        AbstractClickHouseIntegrationTest.AGGREGATE_PREVIEW_SPILL_OFF})
class EnrichScanFilterKeyingIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String SOURCE = "dial_usage_log";
    private static final String ENRICHMENT = "keying_client";
    private static final String TARGET = "keying_label";
    private static final String PIPELINE = "keying-mixed";
    /** The time bound as the key sub-selects render it, up to its epoch-millisecond argument. */
    private static final String KEY_BOUND = "\"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli";

    @BeforeEach
    void setUp() throws Exception {
        truncate();
        IntegrationTables.enrichment(mockMvc, ENRICHMENT, SOURCE, "event_id",
                "[{\"source_name\":\"client_type\",\"name\":\"client_type\",\"type\":\"string\"}]");
        IntegrationTables.enrichment(mockMvc, TARGET, SOURCE, "event_id",
                "[{\"source_name\":\"label\",\"name\":\"label\",\"type\":\"string\",\"nullable\":true}]");
    }

    @AfterEach
    void tearDown() throws Exception {
        mockMvc.perform(delete("/v1/pipelines/" + PIPELINE));
        mockMvc.perform(delete("/v1/tables/" + TARGET));
        mockMvc.perform(delete("/v1/tables/" + ENRICHMENT));
    }

    /** Midnight UTC {@code daysAgo} days before today. */
    private static LocalDate day(int daysAgo) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(daysAgo);
    }

    /** A source row on {@code daysAgo}'s day, ingested at second {@code ingested}, and its enrichment row. */
    private void seed(String eventId, int daysAgo, int ingested, String clientType) {
        execute("INSERT INTO dial_usage_log (event_id, project_id, deployment, request_time, trace_id, core_span_id,"
                + " _ingested_at, total_tokens) VALUES (toUUID('" + eventId + "'),'p','d','" + day(daysAgo)
                + " 00:00:00.000','t','" + eventId + "', toDateTime64('2020-01-01 00:00:00.000', 3, 'UTC')"
                + " + toIntervalSecond(" + ingested + "), 1)");
        execute("INSERT INTO " + ENRICHMENT + " (event_id, request_time, client_type) SELECT event_id, request_time, '"
                + clientType + "' FROM dial_usage_log WHERE event_id = toUUID('" + eventId + "')");
    }

    /** The time bound, the filter's one source-only conjunct, as the pipeline's filter spells it. */
    private static String timeBound() {
        return "request_time >= '" + day(1) + "T00:00:00Z'";
    }

    private void createPipeline() throws Exception {
        final String filter = timeBound() + " AND \\\"" + ENRICHMENT + ".client_type\\\" != 'chat'";
        final String body = "{\"name\":\"" + PIPELINE + "\","
                + Transforms.llm().proseOutputs("label").member() + ","
                + "\"kind\":\"enrich\",\"target\":\"" + TARGET + "\",\"inputs\":[\"" + SOURCE + "\"],"
                + "\"trigger\":{\"kind\":\"schedule\"},\"filter\":\"" + filter + "\",\"enabled\":true}";
        mockMvc.perform(post("/v1/pipelines").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
    }

    private String scan(String body) throws Exception {
        return mockMvc.perform(runnerPost("/v1/pipelines/" + PIPELINE + "/scan")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    /** The most recent finished statement of {@code stage}, read from ClickHouse's own query log. */
    private String lastStatement(String stage) {
        execute("SYSTEM FLUSH LOGS");
        return queryScalar("SELECT query FROM system.query_log WHERE type = 'QueryFinish'"
                + " AND query_id LIKE 'adas-" + PIPELINE + "-" + stage + "-%' ORDER BY event_time_microseconds DESC LIMIT 1",
                "query");
    }

    /** The enrichment's derived table as the statement emits it: from its sub-select up to the join's alias. */
    private static String enrichmentDerivedTable(String query) {
        final int start = query.indexOf("from \"" + ENRICHMENT + "\"");
        assertThat(start).as("a keyed join of %s in %s", ENRICHMENT, query).isNotNegative();
        final int end = query.indexOf(") \"" + ENRICHMENT + "\" on", start);
        assertThat(end).as("the join alias in %s", query).isGreaterThan(start);
        return query.substring(start, end);
    }

    /**
     * The rows the same filter admits over an unkeyed LEFT JOIN, in the scan's keyset order: what the scan returned
     * before its joins were keyed on the filter's source-only conjuncts.
     */
    private List<String> unkeyedRows() {
        final String rows = queryText("SELECT toString(s.event_id) FROM dial_usage_log AS s"
                + " LEFT JOIN " + ENRICHMENT + " AS c ON s.event_id = c.event_id"
                + " WHERE s.request_time >= toDateTime64('" + day(1) + " 00:00:00.000', 3, 'UTC')"
                + " AND c.client_type != 'chat'"
                + " ORDER BY toUnixTimestamp64Milli(s._ingested_at), toString(s.event_id)");
        final List<String> lines = List.of(rows.strip().split("\n"));
        return lines.subList(2, lines.size());
    }

    @Test
    void firstScanWithNoCursorKeysTheEnrichmentJoinOnTheFiltersTimeBound() throws Exception {
        seed("00000000-0000-4000-8000-000000000001", 8, 1, "api");
        seed("00000000-0000-4000-8000-000000000002", 0, 2, "api");
        seed("00000000-0000-4000-8000-000000000003", 0, 3, "chat");
        seed("00000000-0000-4000-8000-000000000004", 0, 4, "web");
        seed("00000000-0000-4000-8000-000000000005", 8, 5, "cli");
        seed("00000000-0000-4000-8000-000000000006", 0, 6, "cli");
        createPipeline();

        final String first = scan("{\"limit\":2}");

        // The key sub-select is bounded by the filter's time bound; the enrichment conjunct stays out of it.
        final String statement = lastStatement("scan");
        final String derived = enrichmentDerivedTable(statement);
        assertThat(derived).contains(KEY_BOUND).doesNotContain("'chat'");
        // The same statement with the bound taken back out of the derived table returns the same page, byte for byte.
        final String unbound = derived.replaceAll(" and " + Pattern.quote(KEY_BOUND) + "\\(\\d+\\)", "");
        assertThat(unbound).isNotEqualTo(derived).doesNotContain(KEY_BOUND);
        assertThat(queryText(statement.replace(derived, unbound))).isEqualTo(queryText(statement));

        // Paging through gives exactly the unkeyed join's rows, in order, with the same page boundaries.
        final List<String> expected = unkeyedRows();
        assertThat(expected).containsExactly("00000000-0000-4000-8000-000000000002",
                "00000000-0000-4000-8000-000000000004", "00000000-0000-4000-8000-000000000006");
        final List<String> read = new ArrayList<>(JsonPath.read(first, "$.rows[*].event_id"));
        assertThat(read).containsExactlyElementsOf(expected.subList(0, 2));
        assertThat((Boolean) JsonPath.read(first, "$.has_more")).isTrue();
        final String cursor = JsonPath.read(first, "$.next_cursor");
        assertThat(cursor).isNotBlank();

        final String second = scan("{\"cursor\":\"" + cursor + "\",\"limit\":2}");
        assertThat(JsonPath.<List<String>>read(second, "$.rows[*].event_id")).containsExactlyElementsOf(expected.subList(2, 3));
        assertThat((Boolean) JsonPath.read(second, "$.has_more")).isFalse();
    }

    @Test
    void previewWithNoFromKeysTheEnrichmentJoinOnTheFiltersTimeBound() throws Exception {
        seed("00000000-0000-4000-8000-000000000011", 8, 1, "api");
        seed("00000000-0000-4000-8000-000000000012", 0, 2, "api");
        seed("00000000-0000-4000-8000-000000000013", 0, 3, "chat");
        createPipeline();

        final String preview = mockMvc.perform(post("/v1/pipelines/" + PIPELINE + "/preview"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(preview, "$.rows[*].event_id"))
                .containsExactly("00000000-0000-4000-8000-000000000012");
        assertThat(enrichmentDerivedTable(lastStatement("preview")))
                .contains(KEY_BOUND).doesNotContain("'chat'");
    }
}
