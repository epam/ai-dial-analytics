package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.service.pipeline.PipelineRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.epam.aidial.analytics.integration.PullFixtures.COLUMNS;
import static com.epam.aidial.analytics.integration.PullFixtures.DECLARATION;
import static com.epam.aidial.analytics.integration.PullFixtures.SETTING;
import static com.epam.aidial.analytics.integration.PullFixtures.SOURCE;
import static com.epam.aidial.analytics.integration.PullFixtures.TRIGGER;
import static com.epam.aidial.analytics.integration.PullFixtures.WRITE;
import static com.epam.aidial.analytics.integration.PullFixtures.column;
import static com.epam.aidial.analytics.integration.PullFixtures.columns;
import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The registry side of a {@code pull} pipeline and its {@code pull-sources} allowlist (capabilities {@code pull-pipeline}
 * and {@code instance-settings}): what is stored, what is refused and when, and what is audited.
 */
class PullPipelineRegistryIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final MediaType JSON = MediaType.APPLICATION_JSON;
    private static final String TARGET = "pr_budgets";
    private static final String OTHER = "pr_other";
    private static final String PIPELINE = "pr-budgets-pull";
    private static final String PATH = "/v1/pipelines/" + PIPELINE;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PipelineRepository pipelines;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM instance_setting");
        PullFixtures.historyTable(mockMvc, TARGET);
    }

    @AfterEach
    void tearDown() throws Exception {
        mockMvc.perform(delete(PATH));
        mockMvc.perform(delete("/v1/tables/" + TARGET));
        mockMvc.perform(delete("/v1/tables/" + OTHER));
        jdbc.update("DELETE FROM instance_setting");
    }

    private ResultActions register(String declaration) throws Exception {
        return registerOn(TARGET, declaration);
    }

    private ResultActions registerOn(String target, String declaration) throws Exception {
        return mockMvc.perform(post("/v1/pipelines").contentType(JSON)
                .content(PullFixtures.pipeline(PIPELINE, target, declaration)));
    }

    private ResultActions patchPipeline(String body) throws Exception {
        return mockMvc.perform(patch(PATH).contentType(JSON).content(body));
    }

    private ResultActions putSetting(String body) throws Exception {
        return mockMvc.perform(put(SETTING).contentType(JSON).content(body));
    }

    private static void refused(ResultActions result, String named) throws Exception {
        result.andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("pipeline_validation_failed"))
                .andExpect(jsonPath("$.message").value(containsString(named)));
    }

    // --- declaration ---------------------------------------------------------------------------------------------------

    @Test
    void declarationReadsBackAsWrittenAndCompiledFillsInTheDefaults() throws Exception {
        register(DECLARATION).andExpect(status().isCreated()).andExpect(jsonPath("$.enabled").value(false));

        mockMvc.perform(get(PATH)).andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("pull"))
                .andExpect(jsonPath("$.source.connection").value("dial-core"))
                .andExpect(jsonPath("$.source.expect.formatVersion").value(1))
                .andExpect(jsonPath("$.source.as_of.max_age").value("3m"))
                .andExpect(jsonPath("$.source.confirm_after").doesNotExist())
                .andExpect(jsonPath("$.columns[2].source").value("limits.month"))
                .andExpect(jsonPath("$.write.key[1]").value("origin"))
                .andExpect(jsonPath("$.guards").doesNotExist())
                .andExpect(jsonPath("$.inputs").doesNotExist())
                .andExpect(jsonPath("$.state.next_run_at").doesNotExist())
                .andExpect(jsonPath("$.state.has_more").doesNotExist());
        mockMvc.perform(get(PATH + "?view=compiled")).andExpect(status().isOk())
                .andExpect(jsonPath("$.guards.max_closed_percent").value(20))
                .andExpect(jsonPath("$.guards.allow_empty").value(false))
                .andExpect(jsonPath("$.source.confirm_after").value("90s"))
                .andExpect(jsonPath("$.inputs").doesNotExist());
    }

    @Test
    void eachFeedServesItsOwnKind() throws Exception {
        PullFixtures.allow(mockMvc);
        register(DECLARATION).andExpect(status().isCreated());
        PullFixtures.enable(mockMvc, PIPELINE);

        mockMvc.perform(get("/v1/pipelines?kind=pull&view=compiled"))
                .andExpect(jsonPath("$.pipelines[*].name").value(hasItem(PIPELINE)))
                .andExpect(jsonPath("$.pipelines[?(@.name=='" + PIPELINE + "')].guards.max_closed_percent").value(hasItem(20)));
        mockMvc.perform(get("/v1/pipelines?kind=enrich&view=compiled"))
                .andExpect(jsonPath("$.pipelines[*].name").value(not(hasItem(PIPELINE))));
        assertThat(pipelines.findDue(Instant.now().plusSeconds(86_400))).extracting("name").doesNotContain(PIPELINE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"filter\":\"id = 'a'\" | filter",
            "\"inputs\":[\"dial_usage_log\"] | inputs",
            "\"sql\":\"INSERT INTO t (a) SELECT 1\" | sql",
            "\"measures\":[{\"name\":\"n\",\"fn\":\"count\"}] | measures",
            "\"transform\":{\"type\":\"llm\"} | transform.type",
            "\"advanced\":{\"rate_rpm\":5} | advanced.rate_rpm"})
    void memberOfAnotherKindIsRefused(String member, String named) throws Exception {
        refused(register(DECLARATION + "," + member), named);
        mockMvc.perform(get(PATH)).andExpect(status().isNotFound());
    }

    @Test
    void pullMemberOnAnotherKindIsRefused() throws Exception {
        refused(mockMvc.perform(post("/v1/pipelines").contentType(JSON).content("{\"name\":\"" + PIPELINE
                + "\",\"kind\":\"aggregate\",\"target\":\"" + TARGET + "\",\"source\":{\"path\":\"v1/x\"}}")), "source.path");
        refused(mockMvc.perform(post("/v1/pipelines").contentType(JSON).content("{\"name\":\"" + PIPELINE
                + "\",\"kind\":\"enrich\",\"target\":\"" + TARGET + "\"," + WRITE + "}")), "write");
    }

    @Test
    void malformedMemberIsRefusedOnDraftToo() throws Exception {
        refused(register(DECLARATION.replace("\"3m\"", "\"3 minutes\"")), "source.as_of.max_age");
        refused(register(TRIGGER.replace("schedule", "group")), "trigger.kind");
        refused(register("\"source\":{\"path\":\"/v1/admin\"}"), "source.path");
        refused(register("\"source\":{\"connection\":\"Dial Core\"}"), "source.connection");
        refused(register("\"write\":{\"mode\":\"append\"}"), "write.mode");
        refused(register("\"guards\":{\"max_closed_percent\":101}"), "guards.max_closed_percent");
        mockMvc.perform(get(PATH)).andExpect(status().isNotFound());
    }

    @Test
    void omittedTriggerKindMeansSchedule() throws Exception {
        register("\"trigger\":{\"cron\":\"0 */5 * * * *\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.trigger.kind").value("schedule"));
    }

    // --- arming --------------------------------------------------------------------------------------------------------

    @Test
    void registrationNeverArms() throws Exception {
        PullFixtures.allow(mockMvc);
        refused(register(DECLARATION + ",\"enabled\":true"), "dry run");
    }

    @Test
    void sourceThatIsNotAllowedCannotBeArmed() throws Exception {
        register(DECLARATION).andExpect(status().isCreated());
        refused(patchPipeline("{\"enabled\":true}"), "pull-sources");
        mockMvc.perform(get(PATH)).andExpect(jsonPath("$.enabled").value(false));

        PullFixtures.allow(mockMvc);
        patchPipeline("{\"enabled\":true}").andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"source.connection", "source.path", "source.records", "columns", "write.mode", "write.key",
            "trigger.cron"})
    void incompleteDeclarationNamesWhatIsMissing(String member) throws Exception {
        final String declaration = switch (member) {
            case "source.connection" -> DECLARATION.replace("\"connection\":\"dial-core\",", "");
            case "source.path" -> DECLARATION.replace("\"path\":\"v1/admin/spending-limits\",", "");
            case "source.records" -> DECLARATION.replace("\"records\":\"budgets\",", "");
            case "columns" -> DECLARATION.replace(COLUMNS + ",", "");
            case "write.mode" -> DECLARATION.replace("\"mode\":\"history\",", "");
            case "write.key" -> DECLARATION.replace("\"key\":[\"id\",\"origin\"],", "");
            default -> DECLARATION.replace(TRIGGER + ",", "");
        };
        PullFixtures.allow(mockMvc);
        register(declaration).andExpect(status().isCreated());
        refused(patchPipeline("{\"enabled\":true}"), member);
    }

    private void refusedToArmOn(String tableColumns, String orderingKey, String schemaExtra, String declaration, String named)
            throws Exception {
        mockMvc.perform(post("/v1/tables").contentType(JSON)
                .content("{\"name\":\"" + OTHER + "\",\"type\":\"source\",\"write\":\"upsert_by_key\"}")).andExpect(status().isCreated());
        mockMvc.perform(post("/v1/tables/" + OTHER + "/schema").contentType(JSON).content("{\"columns\":" + tableColumns
                + ",\"ordering_key\":" + orderingKey + schemaExtra + "}")).andExpect(status().isOk());
        PullFixtures.allow(mockMvc);
        registerOn(OTHER, declaration).andExpect(status().isCreated());
        refused(patchPipeline("{\"enabled\":true}"), named);
    }

    private static String historyColumns(String... extra) {
        return columns(Stream.concat(Stream.of(column("id", "string", false), column("origin", "string", false),
                column("limit_month", "decimal", true), column("valid_from", "timestamp", false),
                column("valid_to", "timestamp", true), column("valid_from_source", "string", false)), Stream.of(extra))
                .toArray(String[]::new));
    }

    private static final String HISTORY_KEY = "[\"id\",\"origin\",\"valid_from\"]";

    @Test
    void unmappedTargetColumnIsRefused() throws Exception {
        refusedToArmOn(historyColumns(column("note", "string", true)), HISTORY_KEY, "", DECLARATION, "'note'");
    }

    @Test
    void historyTargetWithoutValidFromInItsKeyIsRefused() throws Exception {
        refusedToArmOn(historyColumns(), "[\"id\",\"origin\"]", "", DECLARATION, "ordering_key");
    }

    @Test
    void partitionedTargetIsRefused() throws Exception {
        refusedToArmOn(historyColumns(), HISTORY_KEY,
                ",\"partition_by\":{\"column\":\"valid_from\",\"granularity\":\"month\"}", DECLARATION, "partition_by");
    }

    @Test
    void targetWithTtlIsRefused() throws Exception {
        refusedToArmOn(historyColumns(), HISTORY_KEY,
                ",\"ttl\":{\"column\":\"valid_from\",\"interval\":1,\"unit\":\"year\"}", DECLARATION, "ttl");
    }

    @Test
    void historyTargetWithoutValidToIsRefused() throws Exception {
        refusedToArmOn(columns(column("id", "string", false), column("origin", "string", false),
                column("limit_month", "decimal", true), column("valid_from", "timestamp", false),
                column("valid_from_source", "string", false)), HISTORY_KEY, "", DECLARATION, "valid_to");
    }

    @Test
    void latestTargetKeyedDifferentlyIsRefused() throws Exception {
        refusedToArmOn(columns(column("id", "string", false), column("origin", "string", false),
                column("limit_month", "decimal", true)), "[\"id\"]", "",
                DECLARATION.replace("\"mode\":\"history\"", "\"mode\":\"latest\"").replace(",\"changed_at\":\"updatedAt\"", ""),
                "ordering_key");
    }

    @Test
    void appendTargetIsRefused() throws Exception {
        IntegrationTables.source(mockMvc, OTHER, historyColumns(), HISTORY_KEY);
        PullFixtures.allow(mockMvc);
        registerOn(OTHER, DECLARATION).andExpect(status().isCreated());
        refused(patchPipeline("{\"enabled\":true}"), "upsert_by_key");
    }

    @Test
    void keyColumnMustBeMapped() throws Exception {
        PullFixtures.allow(mockMvc);
        register(DECLARATION.replace("{\"column\":\"origin\",\"source\":\"origin\"},", "")).andExpect(status().isCreated());
        refused(patchPipeline("{\"enabled\":true}"), "'origin'");
    }

    @Test
    void systemTargetIsRefused() throws Exception {
        PullFixtures.allow(mockMvc);
        registerOn("pull_runs", DECLARATION).andExpect(status().isCreated());
        patchPipeline("{\"enabled\":true}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("table_is_system"));
    }

    // --- an armed pipeline ---------------------------------------------------------------------------------------------

    @Test
    void enabledPipelineCannotBeRedeclared() throws Exception {
        PullFixtures.allow(mockMvc);
        register(DECLARATION).andExpect(status().isCreated());
        PullFixtures.enable(mockMvc, PIPELINE);

        patchPipeline("{" + DECLARATION.replace("*/5", "*/10") + "}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("pipeline_conflict"));
        patchPipeline("{\"trigger\":{\"cron\":\"0 */10 * * * *\"}}").andExpect(status().isConflict());
        mockMvc.perform(get(PATH)).andExpect(jsonPath("$.trigger.cron").value("0 */5 * * * *"))
                .andExpect(jsonPath("$.generation").value(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"preview", "refresh"})
    void adasRunsNothingItself(String endpoint) throws Exception {
        register(DECLARATION).andExpect(status().isCreated());
        refused(mockMvc.perform(post(PATH + "/" + endpoint)), "Enrichment Runner");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"scan | {}", "group-rows | {\"group_key\":\"a\"}", "materialize | {}",
            "rows | {\"rows\":[{\"id\":\"a\"}]}", "trial-input | {}"})
    void enrichDataPlaneRefusesThePullKind(String endpoint, String body) throws Exception {
        register(DECLARATION).andExpect(status().isCreated());
        refused(mockMvc.perform(runnerPost(PATH + "/" + endpoint).contentType(JSON).content(body)), "pull");
    }

    @Test
    void runRecordTableIsListedQueryableAndNotWritable() throws Exception {
        mockMvc.perform(get("/v1/tables/pull_runs")).andExpect(status().isOk()).andExpect(jsonPath("$.system").value(true))
                .andExpect(jsonPath("$.columns[?(@.name == 'rows_written')].type").value("long"));
        mockMvc.perform(post("/v1/queries/execute-sql").contentType(JSON)
                .content("{\"sql\":\"SELECT pipeline, outcome, held_by, digest FROM pull_runs LIMIT 1\"}")).andExpect(status().isOk());
        mockMvc.perform(post("/v1/tables/pull_runs/rows").contentType(JSON).content("{\"rows\":[{\"run_id\":\"a\"}]}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("table_is_system"));
    }

    // --- audit ---------------------------------------------------------------------------------------------------------

    /** The generations audited from revision {@code from} on; the trail keeps what earlier tests stored under this name. */
    private List<Integer> auditedGenerations(int from) {
        return jdbc.queryForList("SELECT generation::int FROM pipeline_aud WHERE name = ? AND rev >= ? ORDER BY rev",
                Integer.class, PIPELINE, from);
    }

    @Test
    void declarationChangeAndEnableAreAuditedAndTheRevisionReturnsTheOldColumns() throws Exception {
        PullFixtures.allow(mockMvc);
        register(DECLARATION).andExpect(status().isCreated());
        final Integer first = jdbc.queryForObject("SELECT max(rev) FROM pipeline_aud WHERE name = ?", Integer.class, PIPELINE);
        patchPipeline("{" + DECLARATION.replace("limits.month", "limits.monthly") + "}").andExpect(status().isOk());
        PullFixtures.enable(mockMvc, PIPELINE);
        assertThat(auditedGenerations(first)).containsExactly(1, 2, 2);

        final String old = mockMvc.perform(get(PATH + "/revision/" + first)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(old, "$.columns[2].source")).isEqualTo("limits.month");
    }

    // --- the pull-sources setting --------------------------------------------------------------------------------------

    @Test
    void settingReadsBackAsWrittenAndIsNotFoundBefore() throws Exception {
        mockMvc.perform(get(SETTING)).andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("setting_not_found"));
        putSetting(PullFixtures.ALLOW).andExpect(status().isOk());
        mockMvc.perform(get(SETTING)).andExpect(status().isOk())
                .andExpect(jsonPath("$.sources[0].connection").value("dial-core"))
                .andExpect(jsonPath("$.sources[0].path").value("v1/admin/spending-limits"))
                .andExpect(jsonPath("$.updated_at").exists());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{} | sources",
            "{\"sources\":[{\"connection\":\"c\",\"path\":\"/v1/a\"}]} | sources[0].path",
            "{\"sources\":[{\"connection\":\"c\",\"path\":\"v1/../keys\"}]} | sources[0].path",
            "{\"sources\":[{\"connection\":\"c\",\"path\":\"v1/a?full=true\"}]} | sources[0].path",
            "{\"sources\":[{\"connection\":\"C\",\"path\":\"v1/a\"}]} | sources[0].connection",
            "{\"sources\":[{\"connection\":\"c\",\"path\":\"v1/a\"},{\"connection\":\"c\",\"path\":\"v1/a\"}]} | sources[1]"})
    void malformedSettingIsRefused(String body, String named) throws Exception {
        putSetting(body).andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("validation_error"))
                .andExpect(jsonPath("$.message").value(containsString(named)));
        mockMvc.perform(get(SETTING)).andExpect(status().isNotFound());
    }

    @Test
    void sourceInUseCannotBeRemovedUntilThePipelineIsDisabled() throws Exception {
        PullFixtures.allow(mockMvc);
        register(DECLARATION).andExpect(status().isCreated());
        PullFixtures.enable(mockMvc, PIPELINE);

        putSetting(PullFixtures.ALLOW_NONE).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("pull_source_in_use"))
                .andExpect(jsonPath("$.message").value(containsString(PIPELINE)));
        mockMvc.perform(get(SETTING)).andExpect(jsonPath("$.sources.length()").value(1));

        patchPipeline("{\"enabled\":false}").andExpect(status().isOk());
        putSetting(PullFixtures.ALLOW_NONE).andExpect(status().isOk());
        refused(patchPipeline("{\"enabled\":true}"), "pull-sources");
    }

    @Test
    void armingAndRemovalAtTheSameTimeNeverBothSucceed() throws Exception {
        register(DECLARATION).andExpect(status().isCreated());
        for (int round = 0; round < 10; round++) {
            patchPipeline("{\"enabled\":false}").andExpect(status().isOk());
            PullFixtures.allow(mockMvc);
            final CompletableFuture<Integer> arming = CompletableFuture.supplyAsync(() -> statusOf(true));
            final CompletableFuture<Integer> removal = CompletableFuture.supplyAsync(() -> statusOf(false));
            assertThat(List.of(arming.get(), removal.get())).as("round %d", round).containsOnlyOnce(200);
        }
    }

    private int statusOf(boolean arming) {
        try {
            return (arming ? patchPipeline("{\"enabled\":true}") : putSetting(PullFixtures.ALLOW_NONE))
                    .andReturn().getResponse().getStatus();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
