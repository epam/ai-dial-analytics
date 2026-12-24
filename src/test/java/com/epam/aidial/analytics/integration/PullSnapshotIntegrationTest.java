package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.service.pull.PullMetrics;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;

import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The snapshot endpoint and its dry run over real stores (capability {@code pull-pipeline}). */
@ExtendWith(OutputCaptureExtension.class)
class PullSnapshotIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final MediaType JSON = MediaType.APPLICATION_JSON;
    private static final String TARGET = "ps_budgets";
    private static final String PIPELINE = "ps-budgets-pull";
    private static final String PATH = "/v1/pipelines/" + PIPELINE;
    private static final String EDITED = "2026-03-05T09:00:00Z";

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private PullMetrics metrics;

    @BeforeEach
    void setUp() throws Exception {
        clear("pull_runs");
        jdbc.update("DELETE FROM instance_setting");
        PullFixtures.allow(mockMvc);
        PullFixtures.historyTable(mockMvc, TARGET);
        PullFixtures.register(mockMvc, PIPELINE, TARGET, PullFixtures.DECLARATION);
        PullFixtures.enable(mockMvc, PIPELINE);
    }

    @AfterEach
    void tearDown() throws Exception {
        mockMvc.perform(delete(PATH));
        mockMvc.perform(delete("/v1/tables/" + TARGET));
        jdbc.update("DELETE FROM instance_setting");
    }

    // --- requests ------------------------------------------------------------------------------------------------------

    static String item(String id, String month, String updatedAt) {
        return "{\"id\":\"" + id + "\",\"origin\":\"admin\",\"extra\":[1],\"limits\":{\"day\":null,\"month\":" + month
                + "},\"updatedAt\":" + (updatedAt == null ? "null" : "\"" + updatedAt + "\"") + "}";
    }

    /** Built a little after now, so that it is later than every row already written whatever the two clocks say. */
    static String document(String... records) {
        return documentAt(Instant.now().plusSeconds(60), records);
    }

    private static String documentAt(Instant asOf, String... records) {
        return "{\"formatVersion\":1,\"configBuiltAt\":\"" + asOf + "\",\"budgets\":[" + String.join(",", records) + "]}";
    }

    private static String body(int generation, String document, String more) {
        return "{\"generation\":" + generation + more + ",\"document\":" + document + "}";
    }

    private static MockHttpServletRequestBuilder snapshot(String body) {
        return runnerPost(PATH + "/snapshot").contentType(JSON).content(body);
    }

    private ResultActions postDocument(String document) throws Exception {
        return mockMvc.perform(snapshot(body(1, document, "")));
    }

    private ResultActions confirm(String digest, String document) throws Exception {
        return mockMvc.perform(snapshot(body(1, document, ",\"confirm_digest\":\"" + digest + "\"")));
    }

    private static String digest(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.digest");
    }

    private static ResultActions outcome(ResultActions result, String outcome) throws Exception {
        return result.andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value(outcome));
    }

    private ResultActions apply(String... records) throws Exception {
        final String digest = digest(outcome(postDocument(document(records)), "pending"));
        return outcome(confirm(digest, document(records)), "applied");
    }

    private static void refused(ResultActions result, int status, String error, String named) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.error").value(error))
                .andExpect(jsonPath("$.message").value(containsString(named)));
    }

    private String rows() {
        return queryText("SELECT id, toString(limit_month) AS m, toString(valid_from) AS f, toString(valid_to) AS t, valid_from_source AS s"
                + " FROM " + TARGET + " FINAL ORDER BY id, valid_from").lines().skip(2).collect(Collectors.joining("\n"));
    }

    private String runs() {
        return queryText("SELECT outcome, rows_written, arrayStringConcat(held_by, ',') AS h FROM pull_runs WHERE pipeline = '" + PIPELINE
                + "' ORDER BY started_at").lines().skip(2).collect(Collectors.joining("\n"));
    }

    private ResultActions state() throws Exception {
        return mockMvc.perform(get(PATH)).andExpect(status().isOk());
    }

    // --- a run ---------------------------------------------------------------------------------------------------------

    @Test
    void changeIsWrittenOnlyAfterSecondFetchConfirmsIt() throws Exception {
        final String first = document(item("a", "1234567890123456.123456", EDITED), item("b", "null", null));
        final ResultActions pending = outcome(postDocument(first), "pending")
                .andExpect(jsonPath("$.counts.records").value(2)).andExpect(jsonPath("$.counts.open").value(0))
                .andExpect(jsonPath("$.counts.added").value(2)).andExpect(jsonPath("$.counts.changed").value(0))
                .andExpect(jsonPath("$.counts.removed").value(0)).andExpect(jsonPath("$.counts.deferred").value(0))
                .andExpect(jsonPath("$.rows_written").value(0)).andExpect(jsonPath("$.confirm_after_seconds").value(90))
                .andExpect(jsonPath("$.as_of").exists()).andExpect(jsonPath("$.run_id").doesNotExist())
                .andExpect(jsonPath("$.held_by").doesNotExist());
        final String digest = digest(pending);
        assertThat(rows()).isEmpty();
        assertThat(runs()).isEmpty();
        state().andExpect(jsonPath("$.state.last_run_at").doesNotExist());

        outcome(confirm(digest, document(item("a", "1", EDITED), item("b", "null", null))), "mismatched")
                .andExpect(jsonPath("$.digest").doesNotExist());
        assertThat(rows()).isEmpty();

        outcome(confirm(digest, first), "applied").andExpect(jsonPath("$.rows_written").value(2))
                .andExpect(jsonPath("$.digest").value(digest)).andExpect(jsonPath("$.run_id").exists());
        assertThat(rows().lines().findFirst()).contains("a\t1234567890123456.123456\t2026-03-05 09:00:00.000\t\\N\tsource");
        assertThat(rows().lines().skip(1).findFirst().orElseThrow()).startsWith("b\t\\N\t").endsWith("\t\\N\tobserved");

        // The Runner never saw the answer and posts the same body again.
        outcome(confirm(digest, first), "unchanged").andExpect(jsonPath("$.rows_written").value(0))
                .andExpect(jsonPath("$.run_id").exists()).andExpect(jsonPath("$.digest").doesNotExist());
        assertThat(runs()).isEqualTo("applied\t2\t\nunchanged\t0\t");
        state().andExpect(jsonPath("$.state.last_completed_at").exists()).andExpect(jsonPath("$.state.last_error").doesNotExist());
        assertThat(meters.get(PullMetrics.RUNS_COUNTER).tags("pipeline", PIPELINE, "outcome", "applied").counter().count()).isEqualTo(1);
    }

    @Test
    void historyOfOneRecord() throws Exception {
        apply(item("a", "200", "2026-12-01T00:00:00Z"));
        outcome(postDocument(document(item("a", "200.00", "2026-12-20T10:00:00Z"))), "unchanged");
        apply(item("a", "300", "2026-12-20T10:00:00Z")).andExpect(jsonPath("$.rows_written").value(2))
                .andExpect(jsonPath("$.counts.changed").value(1)).andExpect(jsonPath("$.counts.open").value(1));
        assertThat(rows()).isEqualTo("a\t200\t2026-12-01 00:00:00.000\t2026-12-20 10:00:00.000\tsource\n"
                + "a\t300\t2026-12-20 10:00:00.000\t\\N\tsource");

        // Removed (which needs the guard out of the way), then created again.
        mockMvc.perform(patch(PATH).contentType(JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        mockMvc.perform(patch(PATH).contentType(JSON).content("{" + PullFixtures.DECLARATION
                + ",\"guards\":{\"max_closed_percent\":100}}")).andExpect(status().isOk());
        PullFixtures.enable(mockMvc, PIPELINE);
        final String other = document(item("b", "1", null));
        final String digest = digest(outcome(mockMvc.perform(snapshot(body(2, other, ""))), "pending"));
        outcome(mockMvc.perform(snapshot(body(2, document(item("b", "1", null)), ",\"confirm_digest\":\"" + digest + "\""))), "applied")
                .andExpect(jsonPath("$.counts.removed").value(1));
        assertThat(queryScalar("SELECT count() AS c FROM " + TARGET + " FINAL WHERE id = 'a' AND valid_to IS NULL", "c")).isEqualTo("0");
        final String both = document(item("a", "300", "2026-12-20T10:00:00Z"), item("b", "1", null));
        final String again = digest(outcome(mockMvc.perform(snapshot(body(2, both, ""))), "pending"));
        outcome(mockMvc.perform(snapshot(body(2, both, ",\"confirm_digest\":\"" + again + "\""))), "applied");
        assertThat(queryScalar("SELECT count() AS c FROM " + TARGET + " FINAL WHERE id = 'a'", "c")).isEqualTo("3");
        assertThat(rows().lines().filter(row -> row.startsWith("a")).toList().getLast()).endsWith("\t\\N\tobserved");
    }

    @Test
    void laggingViewIsDeferredAndTwoOpenVersionsAreRepaired() throws Exception {
        apply(item("a", "300", "2026-12-20T10:00:00Z"));
        outcome(postDocument(documentAt(Instant.now().minusSeconds(120), item("a", "200", "2026-12-01T00:00:00Z"))), "unchanged")
                .andExpect(jsonPath("$.counts.deferred").value(1));

        execute("INSERT INTO " + TARGET + " (id, origin, limit_month, valid_from, valid_to, valid_from_source) VALUES"
                + " ('a', 'admin', 100, '2026-11-01 00:00:00.000', NULL, 'source')");
        apply(item("a", "300", "2026-12-20T10:00:00Z")).andExpect(jsonPath("$.rows_written").value(1));
        assertThat(rows()).isEqualTo("a\t100\t2026-11-01 00:00:00.000\t2026-12-20 10:00:00.000\tsource\n"
                + "a\t300\t2026-12-20 10:00:00.000\t\\N\tsource");
    }

    @Test
    void everyColumnTypeComparesEqualToWhatItStored() throws Exception {
        mockMvc.perform(delete(PATH)).andExpect(status().is2xxSuccessful());
        mockMvc.perform(delete("/v1/tables/" + TARGET)).andExpect(status().is2xxSuccessful());
        final String[] names = {"i", "l", "b", "d", "t", "u"};
        final String[] types = {"integer", "long", "boolean", "date", "timestamp", "uuid"};
        final String extra = IntStream.range(0, names.length).mapToObj(i -> PullFixtures.column(names[i], types[i], true))
                .collect(Collectors.joining(","));
        PullFixtures.historyTable(mockMvc, TARGET, extra,
                "{\"source_name\":\"e\",\"name\":\"e\",\"type\":\"enum\",\"enum_values\":[\"low\",\"high\"],\"nullable\":true}",
                "{\"source_name\":\"ad\",\"name\":\"ad\",\"type\":\"array\",\"element_type\":\"decimal\"}",
                "{\"source_name\":\"at\",\"name\":\"at\",\"type\":\"array\",\"element_type\":\"timestamp\"}",
                "{\"source_name\":\"m\",\"name\":\"m\",\"type\":\"map\"}");
        final String mapped = Arrays.stream("i,l,b,d,t,u,e,ad,at,m".split(","))
                .map(name -> ",{\"column\":\"" + name + "\",\"source\":\"" + name + "\"}").collect(Collectors.joining());
        PullFixtures.register(mockMvc, PIPELINE, TARGET, PullFixtures.DECLARATION.replace("\"limits.month\"}", "\"limits.month\"}" + mapped));
        PullFixtures.enable(mockMvc, PIPELINE);
        final String full = item("тест \\\"/\\n", "0.1234567890129", null).replace("\"extra\":[1]", "\"i\":-5,\"l\":9223372036854775807,"
                + "\"b\":true,\"d\":\"2026-12-01\",\"t\":\"2026-12-01T02:00:00.123999+02:00\","
                + "\"u\":\"00000000-0000-4000-8000-00000000000A\",\"e\":\"high\",\"ad\":[1.50,-2],"
                + "\"at\":[\"2026-12-01T00:00:00Z\"],\"m\":{\"b\":\"1\",\"a\":\"2\"}");
        final String empty = item("none", "null", null).replace("\"extra\":[1]", "\"i\":null,\"l\":null,\"b\":null,\"d\":null,"
                + "\"t\":null,\"u\":null,\"e\":null,\"ad\":[],\"at\":[],\"m\":{}");
        apply(full, empty);
        outcome(postDocument(document(full, empty)), "unchanged");
    }

    @Test
    void latestReplacesRowAndKeepsWhatLeftTheSnapshot() throws Exception {
        final String table = "ps_latest";
        final String name = "ps-latest-pull";
        IntegrationTables.upsertSource(mockMvc, table, PullFixtures.columns(PullFixtures.column("id", "string", false),
                PullFixtures.column("origin", "string", false), PullFixtures.column("limit_month", "decimal", true)), "[\"id\",\"origin\"]");
        try {
            PullFixtures.register(mockMvc, name, table, PullFixtures.DECLARATION.replace("\"history\"", "\"latest\"")
                    .replace(",\"changed_at\":\"updatedAt\"", ""));
            PullFixtures.enable(mockMvc, name);
            applyTo(name, document(item("w1", "1", null), item("w2", "1", null)), "applied");
            Thread.sleep(5);
            applyTo(name, document(item("w2", "2", null), item("w3", "1", null)), "applied");
            assertThat(queryText("SELECT id, toString(limit_month) AS m FROM " + table + " FINAL ORDER BY id").lines().skip(2).toList())
                    .containsExactly("w1\t1", "w2\t2", "w3\t1");
            applyTo(name, document(), "held");
        } finally {
            mockMvc.perform(delete("/v1/pipelines/" + name));
            mockMvc.perform(delete("/v1/tables/" + table));
        }
    }

    private void applyTo(String name, String document, String expected) throws Exception {
        final String url = "/v1/pipelines/" + name + "/snapshot";
        final String digest = digest(outcome(mockMvc.perform(runnerPost(url).contentType(JSON).content(body(1, document, ""))), "pending"));
        outcome(mockMvc.perform(runnerPost(url).contentType(JSON)
                .content(body(1, document, ",\"confirm_digest\":\"" + digest + "\""))), expected);
    }

    @Test
    void guardHoldsRunUntilItsDigestIsApproved() throws Exception {
        apply(item("a", "1", null), item("b", "1", null));
        final String missing = document(item("a", "1", null));
        final String digest = digest(outcome(postDocument(missing), "pending"));
        outcome(confirm(digest, missing), "held").andExpect(jsonPath("$.held_by[0]").value("max_closed_percent"))
                .andExpect(jsonPath("$.digest").value(digest)).andExpect(jsonPath("$.run_id").exists())
                .andExpect(jsonPath("$.rows_written").value(0));
        state().andExpect(jsonPath("$.state.last_error").value(containsString("max_closed_percent")));
        assertThat(runs().lines().toList().getLast()).isEqualTo("held\t0\tmax_closed_percent");

        final String approval = ",\"approve_held\":true,\"confirm_digest\":\"" + digest + "\"";
        outcome(mockMvc.perform(snapshot(body(1, document(item("c", "1", null)), approval))), "mismatched");
        outcome(mockMvc.perform(snapshot(body(1, missing, approval))), "applied").andExpect(jsonPath("$.counts.removed").value(1));
        state().andExpect(jsonPath("$.state.last_error").doesNotExist());
    }

    // --- refusals ------------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"document\":{}} | generation", "{\"generation\":1} | document", "{\"generation\":1,\"document\":[]} | document",
            "{\"generation\":1,\"document\":null} | document", "{\"generation\":1,\"document\":{},\"approve_held\":true} | confirm_digest",
            "{\"generation\":1,\"document\":{\"a\":secret}} | not valid JSON", "{\"generation\":1,\"document\":{},\"dry\":1} | dry"})
    void malformedRequestIsBadRequest(String body, String named) throws Exception {
        refused(mockMvc.perform(snapshot(body)), 400, "bad_request", named);
    }

    @Test
    void checksRunInOrder() throws Exception {
        final String empty = document();
        mockMvc.perform(post(PATH + "/snapshot").contentType(JSON).content("{}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("runner_contract_required"));
        refused(mockMvc.perform(runnerPost("/v1/pipelines/ps-none/snapshot").contentType(JSON).content(body(1, empty, ""))),
                404, "unknown_pipeline", "ps-none");
        refused(mockMvc.perform(snapshot(body(2, empty, ""))), 409, "pull_declaration_changed", "generation 1");
        state().andExpect(jsonPath("$.state.last_error").doesNotExist());

        mockMvc.perform(patch("/v1/tables/" + TARGET + "/schema").contentType(JSON)
                .content("{\"add\":[" + PullFixtures.column("note", "string", true) + "]}")).andExpect(status().isOk());
        refused(postDocument(empty), 422, "pipeline_validation_failed", "'note'");
        state().andExpect(jsonPath("$.state.last_error").value(containsString("'note'")));

        mockMvc.perform(patch(PATH).contentType(JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        refused(mockMvc.perform(snapshot(body(2, empty, ""))), 409, "pipeline_conflict", "disabled");
    }

    @Test
    void secondRunIsRefusedWhileOneIsInProgress() throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_lock(hashtext('pull_run'), hashtext(?))");
                PreparedStatement unlock = connection.prepareStatement("SELECT pg_advisory_unlock(hashtext('pull_run'), hashtext(?))")) {
            lock.setString(1, PIPELINE);
            lock.execute();
            try {
                refused(postDocument(document()), 409, "pull_in_progress", PIPELINE);
            } finally {
                unlock.setString(1, PIPELINE);
                unlock.execute();
            }
        }
        state().andExpect(jsonPath("$.state.last_error").doesNotExist());
        outcome(postDocument(document()), "unchanged");
    }

    @Test
    void refusedSnapshotIsVisibleInTheStateAndRecovers() throws Exception {
        refused(postDocument(documentAt(Instant.now().minus(10, ChronoUnit.MINUTES))), 422, "snapshot_stale", "max_age");
        state().andExpect(jsonPath("$.state.last_error").value(containsString("max_age")))
                .andExpect(jsonPath("$.state.last_run_at").exists()).andExpect(jsonPath("$.state.last_completed_at").doesNotExist());
        refused(postDocument(document().replace("\"formatVersion\":1", "\"formatVersion\":2")), 422,
                "snapshot_format_unsupported", "formatVersion");
        outcome(postDocument(document()), "unchanged");
        state().andExpect(jsonPath("$.state.last_error").doesNotExist()).andExpect(jsonPath("$.state.last_completed_at").exists());
        assertThat(meters.get(PullMetrics.REFUSALS_COUNTER).tags("pipeline", PIPELINE, "error", "snapshot_stale").counter().count())
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pipeline_aud WHERE name = ? AND rev > "
                + "(SELECT max(rev) FROM pipeline_aud WHERE name = ? AND enabled)", Integer.class, PIPELINE, PIPELINE))
                .as("a run is not audited").isZero();
    }

    @Test
    void rejectedValueReachesNoResponseLogOrState(CapturedOutput output) throws Exception {
        final String marker = "secret-policy-name";
        final String response = postDocument(document(item("a", "\"" + marker + "\"", null)))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.error").value("snapshot_invalid"))
                .andExpect(jsonPath("$.message").value(containsString("record 1")))
                .andExpect(jsonPath("$.message").value(containsString("limit_month"))).andReturn().getResponse().getContentAsString();
        final String state = state().andReturn().getResponse().getContentAsString();
        assertThat(response + state + output.getAll()).contains("limit_month").doesNotContain(marker);
    }

    /** ClickHouse refuses such text or stores it changed, so the run would fail or repeat for ever. */
    @ParameterizedTest
    @ValueSource(strings = {"a\\ud800", "a\\udc00"})
    void textThatClickHouseCannotStoreIsRefusedUpFront(String id) throws Exception {
        refused(postDocument(document(item(id, "1", null))), 422, "snapshot_invalid", "record 1, column 'id'");
    }

    @Test
    void tooManyRecordsAndTooManyBytesAreTooLarge() throws Exception {
        final String[] records = new String[50_001];
        Arrays.fill(records, "{}");
        refused(postDocument(document(records)), 413, "payload_too_large", "pull.max-records");
        final byte[] large = new byte[64 * 1024 * 1024 + 1];
        Arrays.fill(large, (byte) ' ');
        refused(mockMvc.perform(runnerPost(PATH + "/snapshot").contentType(JSON).content(large)), 413, "payload_too_large",
                "pull.max-request-bytes");
    }

    @Test
    void missingRunTableRefusesBeforeAnyRowIsWritten() throws Exception {
        final String document = document(item("a", "1", null));
        final String digest = digest(outcome(postDocument(document), "pending"));
        execute("RENAME TABLE pull_runs TO pull_runs_away");
        try {
            refused(confirm(digest, document), 503, "clickhouse_unavailable", "");
        } finally {
            execute("RENAME TABLE pull_runs_away TO pull_runs");
        }
        assertThat(rows()).isEmpty();
        state().andExpect(jsonPath("$.state.last_error").value("ClickHouse is currently unavailable"));
        outcome(confirm(digest, document), "applied");
    }

    @Test
    void runInterruptedBeforeOrAfterItsInsertIsBroughtToTheSameState() throws Exception {
        final String document = document(item("a", "200", EDITED));
        String digest = digest(outcome(postDocument(document), "pending"));

        // A constraint no row meets makes ClickHouse refuse the insert itself.
        execute("ALTER TABLE " + TARGET + " ADD CONSTRAINT refused CHECK id = 'none'");
        try {
            refused(confirm(digest, document), 503, "clickhouse_unavailable", "ClickHouse");
        } finally {
            execute("ALTER TABLE " + TARGET + " DROP CONSTRAINT refused");
        }
        assertThat(rows()).isEmpty();
        assertThat(runs()).isEmpty();

        execute("ALTER TABLE pull_runs ADD CONSTRAINT refused CHECK pipeline = 'none'");
        try {
            digest = digest(outcome(postDocument(document), "pending"));
            refused(confirm(digest, document), 503, "clickhouse_unavailable", "ClickHouse");
        } finally {
            execute("ALTER TABLE pull_runs DROP CONSTRAINT refused");
        }
        final String written = rows();
        assertThat(written).contains("200");
        assertThat(runs()).isEmpty();

        outcome(postDocument(document), "unchanged").andExpect(jsonPath("$.run_id").exists());
        assertThat(rows()).isEqualTo(written);
        assertThat(runs()).contains("unchanged");
    }

    // --- dry run -------------------------------------------------------------------------------------------------------

    private ResultActions preview(String document) throws Exception {
        return mockMvc.perform(runnerPost(PATH + "/snapshot/preview").contentType(JSON).content(body(1, document, "")));
    }

    @Test
    void dryRunShowsTheChangesAndWritesNothing() throws Exception {
        apply(item("a", "200", "2026-12-01T00:00:00Z"), item("b", "1", null));
        final String before = rows();
        final String runsBefore = runs();
        mockMvc.perform(patch(PATH).contentType(JSON).content("{\"enabled\":false}")).andExpect(status().isOk());

        outcome(preview(document(item("a", "300.50", EDITED), item("c", "5", null))), "held")
                .andExpect(jsonPath("$.held_by[0]").value("max_closed_percent")).andExpect(jsonPath("$.digest").exists())
                .andExpect(jsonPath("$.counts.added").value(1)).andExpect(jsonPath("$.changes.length()").value(3))
                .andExpect(jsonPath("$.changes[0].op").value("change")).andExpect(jsonPath("$.changes[0].key.id").value("a"))
                .andExpect(jsonPath("$.changes[0].before.limit_month").value(200))
                .andExpect(jsonPath("$.changes[0].after.limit_month").value(300.5))
                .andExpect(jsonPath("$.changes[1].op").value("add")).andExpect(jsonPath("$.changes[1].before").doesNotExist())
                .andExpect(jsonPath("$.changes[2].op").value("remove")).andExpect(jsonPath("$.changes[2].after").doesNotExist())
                .andExpect(jsonPath("$.hidden_columns").doesNotExist());
        outcome(preview(document(item("a", "200", null), item("b", "1", null), item("c", "5", null))), "pending");
        outcome(preview(document(item("a", "200", null), item("b", "1", null))), "unchanged");
        assertThat(rows()).isEqualTo(before);
        assertThat(runs()).isEqualTo(runsBefore);

        mockMvc.perform(put(PullFixtures.SETTING)
                .contentType(JSON).content(PullFixtures.ALLOW_NONE)).andExpect(status().isOk());
        refused(preview(document()), 422, "pipeline_validation_failed", "pull-sources");
    }

    // --- metrics -------------------------------------------------------------------------------------------------------

    @Test
    void stalenessFollowsTheStoredStateAndTheEnabledFlag() throws Exception {
        jdbc.update("UPDATE pipeline SET updated_at = now() - interval '2 hours', last_completed_at = now() - interval '1 hour'"
                + " WHERE name = ?", PIPELINE);
        metrics.refresh();
        assertThat(staleness()).isBetween(3590d, 3700d);
        refused(postDocument(document("7")), 422, "snapshot_invalid", "record 1");
        metrics.refresh();
        assertThat(staleness()).isGreaterThanOrEqualTo(3590d);
        outcome(postDocument(document()), "unchanged");
        metrics.refresh();
        assertThat(staleness()).isLessThan(60d);

        mockMvc.perform(patch(PATH).contentType(JSON).content("{\"enabled\":false}")).andExpect(status().isOk());
        assertThat(meters.find(PullMetrics.STALENESS_GAUGE).tag("pipeline", PIPELINE).gauge()).isNull();
        metrics.refresh();
        assertThat(meters.find(PullMetrics.STALENESS_GAUGE).tag("pipeline", PIPELINE).gauge()).isNull();
        mockMvc.perform(delete(PATH)).andExpect(status().is2xxSuccessful());
        assertThat(meters.find(PullMetrics.REFUSALS_COUNTER).tag("pipeline", PIPELINE).counters()).isEmpty();
    }

    private double staleness() {
        return meters.get(PullMetrics.STALENESS_GAUGE).tag("pipeline", PIPELINE).gauge().value();
    }

    // --- at the limit --------------------------------------------------------------------------------------------------

    @Test
    void runAtTheRecordLimitIsOnePart() throws Exception {
        apply(limitRecords("1"));
        execute("SYSTEM STOP MERGES " + TARGET);
        try {
            apply(limitRecords("2")).andExpect(jsonPath("$.rows_written").value(100_000));
            assertThat(queryScalar("SELECT max(rows) AS r FROM system.parts WHERE database = currentDatabase() AND table = '" + TARGET
                    + "' AND active", "r")).isEqualTo("100000");
        } finally {
            execute("SYSTEM START MERGES " + TARGET);
        }
    }

    private static String[] limitRecords(String amount) {
        return IntStream.range(0, 50_000).mapToObj(i -> item("k" + i, amount, null)).toArray(String[]::new);
    }
}
