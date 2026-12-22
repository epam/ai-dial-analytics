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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A row-grain enrich pipeline binding a payload body, under a filter that also reads another enrichment: the scan, the
 * preview and the trial-input read join the payload for the keys of their own page, chosen first with the whole filter,
 * so a read with no lower cursor bound no longer hashes every body of its span (see the {@code enrichment-runtime} spec,
 * "A row-grain scan page reads its deferred enrichments for the page's keys only").
 *
 * <p>The pipeline budget's memory ceiling is lowered so that the bodies of the whole span exceed it while a page's do
 * not. {@code _ingested_at} is past-dated with the safety lag off, as in the scan tests. Requires Docker.
 */
@TestPropertySource(properties = {AbstractClickHouseIntegrationTest.SCAN_SAFETY_LAG_OFF,
        AbstractClickHouseIntegrationTest.GROUP_FETCH_MAX_BYTES_4KB,
        AbstractClickHouseIntegrationTest.AGGREGATE_WINDOW_LIMIT_3,
        AbstractClickHouseIntegrationTest.AGGREGATE_PREVIEW_MEMORY_1KB,
        AbstractClickHouseIntegrationTest.AGGREGATE_PREVIEW_SPILL_OFF,
        EnrichScanPageKeyedIntegrationTest.PIPELINE_MEMORY_128MB})
class EnrichScanPageKeyedIntegrationTest extends AbstractClickHouseIntegrationTest {

    static final String PIPELINE_MEMORY_128MB = "pipeline.budget.max-memory=128MB";
    /** The same ceiling, as the {@code max_memory_usage} a hand-run statement is held to. */
    private static final long CEILING_BYTES = 128L * 1024 * 1024;

    private static final String SOURCE = "dial_usage_log";
    private static final String CLIENT = "page_keyed_client";
    private static final String TARGET = "page_keyed_label";
    private static final String PIPELINE = "page-keyed";
    private static final String BODY = "dial_usage_log_payload.request_body";
    private static final String PAGE_KEY = "__adas_scan_key";

    @BeforeEach
    void setUp() throws Exception {
        truncate();
        IntegrationTables.enrichment(mockMvc, CLIENT, SOURCE, "event_id",
                "[{\"source_name\":\"client_type\",\"name\":\"client_type\",\"type\":\"string\"}]");
        IntegrationTables.enrichment(mockMvc, TARGET, SOURCE, "event_id",
                "[{\"source_name\":\"label\",\"name\":\"label\",\"type\":\"string\",\"nullable\":true}]");
    }

    @AfterEach
    void tearDown() throws Exception {
        mockMvc.perform(delete("/v1/pipelines/" + PIPELINE));
        mockMvc.perform(delete("/v1/tables/" + TARGET));
        mockMvc.perform(delete("/v1/tables/" + CLIENT));
    }

    private static LocalDate day(int daysAgo) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(daysAgo);
    }

    /** A source row of {@code daysAgo}'s day ingested at second {@code ingested}, with its client row. */
    private void seedSource(String eventId, int daysAgo, int ingested, String clientType) {
        execute("INSERT INTO dial_usage_log (event_id, project_id, deployment, request_time, trace_id, core_span_id,"
                + " _ingested_at, total_tokens) VALUES (toUUID('" + eventId + "'),'p','d','" + day(daysAgo)
                + " 00:00:00.000','t','" + eventId + "', toDateTime64('2020-01-01 00:00:00.000', 3, 'UTC')"
                + " + toIntervalSecond(" + ingested + "), 1)");
        execute("INSERT INTO " + CLIENT + " (event_id, request_time, client_type) SELECT event_id, request_time, '"
                + clientType + "' FROM dial_usage_log WHERE event_id = toUUID('" + eventId + "')");
    }

    /** A payload row for {@code eventId} whose body is {@code bytes} copies of {@code fill}, at version {@code updated}. */
    private void seedBody(String eventId, int bytes, char fill, int updated) {
        execute("INSERT INTO dial_usage_log_payload (event_id, request_time, trace_id, core_span_id, request_body, _updated_at)"
                + " SELECT event_id, request_time, trace_id, core_span_id, " + repeated(fill, bytes) + ","
                + " toDateTime64('2020-01-01 00:00:00.000', 3, 'UTC') + toIntervalSecond(" + updated + ")"
                + " FROM dial_usage_log WHERE event_id = toUUID('" + eventId + "')");
    }

    /** {@code bytes} copies of {@code fill}, built from 1000-character chunks past ClickHouse's per-call repeat cap. */
    private static String repeated(char fill, int bytes) {
        return bytes % 1000 == 0
                ? "repeat(repeat('" + fill + "', 1000), " + bytes / 1000 + ")"
                : "repeat('" + fill + "', " + bytes + ")";
    }

    private static String id(int n) {
        return "00000000-0000-4000-8000-%012d".formatted(n);
    }

    private void createPipeline() throws Exception {
        final String filter = "request_time >= '" + day(1) + "T00:00:00Z' AND \\\"" + CLIENT + ".client_type\\\" != 'chat'";
        final String transform = Transforms.llm()
                .requestTemplate("{\"messages\":[{\"role\":\"user\",\"content\":\"Body: {{body}}\"}]}")
                .input("body", BODY)
                .proseOutputs("label")
                .member();
        mockMvc.perform(post("/v1/pipelines").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + PIPELINE + "\"," + transform + ",\"kind\":\"enrich\",\"target\":\"" + TARGET
                                + "\",\"inputs\":[\"" + SOURCE + "\"],\"trigger\":{\"kind\":\"schedule\"},\"filter\":\""
                                + filter + "\",\"enabled\":true}"))
                .andExpect(status().isCreated());
    }

    private String scan(String body) throws Exception {
        return mockMvc.perform(runnerPost("/v1/pipelines/" + PIPELINE + "/scan")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String lastStatement(String stage) {
        execute("SYSTEM FLUSH LOGS");
        return queryScalar("SELECT query FROM system.query_log WHERE type = 'QueryFinish'"
                + " AND query_id LIKE 'adas-" + PIPELINE + "-" + stage + "-%' ORDER BY event_time_microseconds DESC LIMIT 1",
                "query");
    }

    /**
     * The same filter over an unkeyed join, read final, in the scan's keyset order: each admitted row's event id and the
     * length of its body (0 when it has none), as the scan returned them before any join was keyed.
     */
    private Map<String, Long> unshapedRows() {
        final String text = queryText("SELECT toString(s.event_id), length(ifNull(p.request_body, ''))"
                + " FROM dial_usage_log AS s"
                + " LEFT JOIN " + CLIENT + " AS c ON s.event_id = c.event_id"
                + " LEFT JOIN dial_usage_log_payload AS p ON s.event_id = p.event_id AND s.request_time = p.request_time"
                + " WHERE s.request_time >= toDateTime64('" + day(1) + " 00:00:00.000', 3, 'UTC') AND c.client_type != 'chat'"
                + " ORDER BY toUnixTimestamp64Milli(s._ingested_at), toString(s.event_id) SETTINGS final = 1");
        final List<String> lines = List.of(text.strip().split("\n"));
        final Map<String, Long> rows = new LinkedHashMap<>();
        for (final String line : lines.subList(2, lines.size())) {
            final String[] cells = line.split("\t");
            rows.put(cells[0], Long.parseLong(cells[1]));
        }
        return rows;
    }

    /** Each scanned row's event id and body length (0 for a null or empty body), in page order. */
    private static Map<String, Long> bodies(String page) {
        final List<Map<String, Object>> rows = JsonPath.read(page, "$.rows");
        final Map<String, Long> read = new LinkedHashMap<>();
        for (final Map<String, Object> row : rows) {
            final Object body = row.get(BODY);
            read.put(String.valueOf(row.get("event_id")), body == null ? 0L : (long) body.toString().length());
        }
        return read;
    }

    @Test
    void filterOnAnotherEnrichmentStillDecidesThePageAndTheBodyIsJoinedForItsKeysOnly() throws Exception {
        seedSource(id(1), 0, 1, "chat");
        seedSource(id(2), 0, 2, "chat");
        seedSource(id(3), 0, 3, "api");
        seedSource(id(4), 0, 4, "web");
        seedSource(id(5), 0, 5, "cli");
        for (int n = 1; n <= 5; n++) {
            seedBody(id(n), 10, 'a', 1);
        }
        createPipeline();

        final String first = scan("{\"limit\":2}");

        assertThat(bodies(first).keySet()).containsExactly(id(3), id(4));
        assertThat((Boolean) JsonPath.read(first, "$.has_more")).isTrue();
        final String statement = lastStatement("scan");
        assertThat(statement).contains("left outer join \"dial_usage_log_payload\" on").contains(PAGE_KEY);
        final int page = statement.indexOf("(select \"" + PAGE_KEY + "\"");
        assertThat(statement.indexOf("(select \"" + PAGE_KEY + "\"", page + 1)).as("K in the ON and in the WHERE").isPositive();
    }

    /**
     * Paged to the end, the page-keyed scan returns the unshaped rows: a row with no payload row, a payload key with
     * two unmerged versions (the later one is read), rows ingested in the same second, and a body over 1 MB. Each
     * page's statement and the same statement rendered unshaped return identical rows.
     */
    @Test
    void thePageKeyedScanReturnsTheUnshapedRowsPageByPage() throws Exception {
        seedSource(id(11), 8, 1, "api");
        seedSource(id(12), 0, 2, "api");
        seedSource(id(13), 0, 2, "web");
        seedSource(id(14), 0, 3, "chat");
        seedSource(id(15), 0, 4, "cli");
        seedSource(id(16), 0, 4, "api");
        seedSource(id(17), 0, 5, "web");
        seedBody(id(11), 10, 'a', 1);
        seedBody(id(12), 20, 'b', 1);
        seedBody(id(13), 30, 'c', 1);
        seedBody(id(13), 33, 'd', 2);
        seedBody(id(14), 40, 'e', 1);
        seedBody(id(15), 1_500_000, 'f', 1);
        // id(16) has no payload row.
        seedBody(id(17), 70, 'g', 1);
        createPipeline();

        final Map<String, Long> expected = unshapedRows();
        assertThat(expected.keySet()).containsExactly(id(12), id(13), id(15), id(16), id(17));
        assertThat(expected.get(id(13))).isEqualTo(33L);

        final Map<String, Long> read = new LinkedHashMap<>();
        final List<Boolean> hasMore = new ArrayList<>();
        String cursor = null;
        do {
            final String page = scan(cursor == null ? "{\"limit\":2}" : "{\"cursor\":\"" + cursor + "\",\"limit\":2}");
            read.putAll(bodies(page));
            hasMore.add(JsonPath.read(page, "$.has_more"));
            cursor = hasMore.getLast() ? JsonPath.read(page, "$.next_cursor") : null;
            final String statement = lastStatement("scan");
            assertThat(queryText(unshaped(statement) + " SETTINGS final = 1")).isEqualTo(queryText(statement + " SETTINGS final = 1"));
        } while (cursor != null);

        assertThat(read).containsExactlyEntriesOf(expected);
        assertThat(hasMore).containsExactly(true, true, false);
    }

    /**
     * The span's bodies exceed the memory ceiling, so the scan's statement rendered unshaped — the payload joined for
     * the whole span — is refused under it; the first scan and the scan from its cursor, two rows each, both fit.
     */
    @Test
    void scanWhoseSpanExceedsTheBudgetFitsWhenItReadsBodiesForItsPageOnly() throws Exception {
        seedSpan();
        createPipeline();

        final String first = scan("{\"limit\":2}");
        assertThat(bodies(first).keySet()).containsExactly(id(101), id(102));
        assertThat(bodies(first).values()).containsOnly((long) SPAN_BODY_BYTES);
        assertRefusedOverCeiling(unshaped(lastStatement("scan")));

        final String second = scan("{\"cursor\":\"" + JsonPath.read(first, "$.next_cursor") + "\",\"limit\":2}");
        assertThat(bodies(second).keySet()).containsExactly(id(103), id(104));
    }

    /** A preview with no {@code from} over the same span samples five rows, newest first, where unshaped it is refused. */
    @Test
    void unwindowedPreviewOverBudgetSizedSpanReadsBodiesForItsSampleOnly() throws Exception {
        seedSpan();
        createPipeline();

        final String preview = mockMvc.perform(post("/v1/pipelines/" + PIPELINE + "/preview"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(preview, "$.rows[*].event_id"))
                .containsExactly(id(100 + SPAN_ROWS), id(99 + SPAN_ROWS), id(98 + SPAN_ROWS), id(97 + SPAN_ROWS), id(96 + SPAN_ROWS));
        final String statement = lastStatement("preview");
        assertThat(statement).contains(PAGE_KEY).contains("desc limit 5)");
        assertRefusedOverCeiling(unshaped(statement));
    }

    /**
     * The runner's trial-input read over the same span returns its newest row with its whole body, keyed as the scan
     * keys a row, and its statement is page-keyed: unshaped it would be refused like the sample beside it.
     */
    @Test
    void trialInputReadOverBudgetSizedSpanReadsBodiesForItsRowsOnly() throws Exception {
        seedSpan();
        createPipeline();

        final String body = mockMvc.perform(runnerPost("/v1/pipelines/" + PIPELINE + "/trial-input")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        final List<Map<String, Object>> inputRows = JsonPath.read(body, "$.input_rows");
        assertThat(inputRows).hasSize(1);
        assertThat(inputRows.getFirst()).containsEntry("event_id", id(100 + SPAN_ROWS));
        assertThat(inputRows.getFirst().get(BODY).toString()).hasSize(SPAN_BODY_BYTES);
        final String statement = lastStatement("trial-input");
        assertThat(statement).contains(PAGE_KEY).contains("desc limit 1)");
        assertRefusedOverCeiling(unshaped(statement));
    }

    /** Rows tying on version, the page selection re-ordered at random: every row the read keeps still finds its body. */
    @Test
    void thePageKeysAreEvaluatedOnce() throws Exception {
        for (int n = 1; n <= 12; n++) {
            seedSource(id(200 + n), 0, 1, "api");
            seedBody(id(200 + n), 10 + n, 'x', 1);
        }
        createPipeline();

        scan("{\"limit\":5}");
        final String statement = lastStatement("scan");
        // Two evaluations of K would choose different rows, and a row the outer WHERE kept would then miss its body.
        final String randomized = statement.replace(
                "order by toUnixTimestamp64Milli(\"_ingested_at\") asc, toString(\"event_id\") asc limit 5)", "order by rand() limit 5)");
        assertThat(randomized).isNotEqualTo(statement);
        for (int run = 0; run < 10; run++) {
            final List<String> lines = List.of(queryText(randomized + " SETTINGS final = 1").strip().split("\n"));
            assertThat(lines.subList(2, lines.size())).hasSize(5).allSatisfy(line -> assertThat(line).contains("xxxxxxxxxx"));
        }
    }

    private static final int SPAN_BODY_BYTES = 2_000_000;

    /**
     * Enough rows that the span's raw body bytes alone (about 192 MB) exceed the ceiling: a hash build holds at least
     * those bytes, so the unshaped statement is refused whatever overhead the server adds on top of them.
     */
    private static final int SPAN_ROWS = 96;

    /** {@link #SPAN_ROWS} source rows of today, ingested one second apart, each with a body of {@link #SPAN_BODY_BYTES}. */
    private void seedSpan() {
        assertThat((long) SPAN_ROWS * SPAN_BODY_BYTES).isGreaterThan(CEILING_BYTES);
        for (int n = 1; n <= SPAN_ROWS; n++) {
            seedSource(id(100 + n), 0, n, "api");
            seedBody(id(100 + n), SPAN_BODY_BYTES, (char) ('a' + n % 26), 1);
        }
    }

    /**
     * Runs {@code sql} under the memory ceiling and asserts that the server refused it for memory and never finished it.
     *
     * <p>Judged by the server's query log, not by the exception the client throws: the client retries this refusal and
     * reports its last attempt only, which can fail in another way. {@code FORMAT Null} keeps a statement that is not
     * refused from filling the test's heap with the span's bodies.
     */
    private void assertRefusedOverCeiling(String sql) {
        final String run = "over-ceiling-" + UUID.randomUUID();
        final Throwable reported = catchThrowable(() -> queryText(sql + " SETTINGS final = 1, max_memory_usage = " + CEILING_BYTES
                + ", log_comment = '" + run + "' FORMAT Null"));
        execute("SYSTEM FLUSH LOGS");
        final String outcomes = queryScalar("SELECT arrayStringConcat(arraySort(groupUniqArray(if(type = 'QueryFinish', 'finished',"
                + " errorCodeToName(exception_code)))), ',') AS outcomes FROM system.query_log WHERE type != 'QueryStart'"
                + " AND log_comment = '" + run + "'", "outcomes");
        assertThat(outcomes).as("outcomes of the unshaped statement; the client reported %s", reported == null ? "none" : reported.getCause())
                .contains("MEMORY_LIMIT_EXCEEDED").doesNotContain("finished");
    }

    /**
     * {@code statement} rendered as the scan rendered it before deferred enrichments were page-keyed: the payload joined
     * as a derived table keyed on the span's predicates — the identity join's own key sets, which carry exactly those
     * predicates — and no restriction to the page's keys.
     */
    private static String unshaped(String statement) {
        final String k = parenthesized(statement, "(select \"" + PAGE_KEY + "\"");
        String sql = statement
                .replace(" and ((\"dial_usage_log_payload\".\"event_id\", \"dial_usage_log_payload\".\"request_time\") IN " + k + ")", "")
                .replace(" and (((\"dial_usage_log\".\"event_id\", \"dial_usage_log\".\"request_time\") IN " + k + ") or "
                        + "\"dial_usage_log\".\"event_id\" is null or \"dial_usage_log\".\"request_time\" is null)", "");
        assertThat(sql).as("both page-key restrictions removed").doesNotContain(PAGE_KEY);
        final String client = parenthesized(sql, "(select \"" + CLIENT + "\".\"event_id\"");
        final String payload = client.replace("\"" + CLIENT + "\".\"client_type\"", "\"dial_usage_log_payload\".\"request_body\"")
                .replace(CLIENT, "dial_usage_log_payload");
        final String bare = "left outer join \"dial_usage_log_payload\" on";
        assertThat(sql).contains(bare);
        return sql.replace(bare, "left outer join " + payload + " \"dial_usage_log_payload\" on");
    }

    /** The parenthesized text of {@code sql} starting at the first {@code opening}, up to its matching parenthesis. */
    private static String parenthesized(String sql, String opening) {
        final int from = sql.indexOf(opening);
        assertThat(from).as("%s in %s", opening, sql).isNotNegative();
        int depth = 0;
        for (int i = from; i < sql.length(); i++) {
            final char c = sql.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return sql.substring(from, i + 1);
            }
        }
        throw new AssertionError("unbalanced: " + sql);
    }
}
