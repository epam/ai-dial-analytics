package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.web.security.JwtTestTokens;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;

import static com.epam.aidial.analytics.integration.PullSnapshotIntegrationTest.document;
import static com.epam.aidial.analytics.integration.PullSnapshotIntegrationTest.item;
import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Who may post a snapshot, approve a held one and see the values of a dry run (capability {@code pull-pipeline}). */
class PullSnapshotAuthIntegrationTest extends AbstractOidcAuthIntegrationTest {

    private static final String TARGET = "psa_budgets";
    private static final String PIPELINE = "psa-budgets-pull";
    private static final String PATH = "/v1/pipelines/" + PIPELINE;
    private static final String ACCESS = "/v1/tables/" + TARGET + "/access";
    /** Carries no mapped privilege: what it may do on the target comes from the table's access entries. */
    private static final String RUNNER_ROLE = "psa-runner";

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        as("admin", put(PullFixtures.SETTING).content(PullFixtures.ALLOW)).andExpect(status().isOk());
        as("admin", post("/v1/tables").content("{\"name\":\"" + TARGET + "\",\"type\":\"source\",\"write\":\"upsert_by_key\"}"))
                .andExpect(status().isCreated());
        as("admin", post("/v1/tables/" + TARGET + "/schema").content("{\"columns\":" + PullFixtures.columns(
                PullFixtures.column("id", "string", false), PullFixtures.column("origin", "string", false),
                PullFixtures.column("limit_month", "decimal", true).replace("}", ",\"sensitive\":true}"),
                PullFixtures.column("valid_from", "timestamp", false), PullFixtures.column("valid_to", "timestamp", true),
                PullFixtures.column("valid_from_source", "string", false))
                + ",\"ordering_key\":[\"id\",\"origin\",\"valid_from\"]}")).andExpect(status().isOk());
        as("admin", post("/v1/pipelines").content(PullFixtures.pipeline(PIPELINE, TARGET, PullFixtures.DECLARATION)))
                .andExpect(status().isCreated());
        as("admin", patch(PATH).content("{\"enabled\":true}")).andExpect(status().isOk());
    }

    @AfterEach
    void tearDown() throws Exception {
        as("admin", delete(PATH));
        as("admin", delete("/v1/tables/" + TARGET));
        jdbc.update("DELETE FROM instance_setting");
    }

    @Test
    void runNeedsWriteOnTheTarget() throws Exception {
        run("author", document(item("a", "1", null)), "").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("pipeline_access_denied"));

        grant("author", "\"privileges\":[\"write\"]");
        run("author", document(item("a", "1", null)), "").andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("pending"));
    }

    @Test
    void onlyAnAdministratorApprovesHeldRun() throws Exception {
        grant(RUNNER_ROLE, "\"privileges\":[\"write\"]");
        final String first = document(item("a", "1", null), item("b", "1", null));
        run(RUNNER_ROLE, first, confirming(run(RUNNER_ROLE, first, ""))).andExpect(jsonPath("$.outcome").value("applied"));

        final String fewer = document(item("a", "1", null));
        final String confirm = confirming(run(RUNNER_ROLE, fewer, ""));
        run(RUNNER_ROLE, fewer, confirm).andExpect(jsonPath("$.outcome").value("held"));
        run(RUNNER_ROLE, fewer, confirm + ",\"approve_held\":true").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));

        final String runId = JsonPath.read(run("admin", fewer, confirm + ",\"approve_held\":true").andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("applied")).andReturn().getResponse().getContentAsString(), "$.run_id");
        final String approvals = as("admin", post("/v1/queries/execute-sql").content("{\"sql\":\"SELECT approved_by FROM pull_runs "
                + "WHERE run_id = '" + runId + "'\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(approvals).contains("admin-user");
    }

    @Test
    void dryRunNeedsRegistryAdminAndBothPrivilegesOnTheTarget() throws Exception {
        final String document = document(item("a", "1", null));
        grant(RUNNER_ROLE, "\"privileges\":[\"read\",\"write\"]");
        preview(RUNNER_ROLE, document).andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("forbidden"));

        // Reads every table, writes none.
        preview("registry", document).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("pipeline_access_denied"));
    }

    @Test
    void dryRunNamesTheColumnsItHides() throws Exception {
        grant("author", "\"privileges\":[\"read\",\"write\"]");
        preview("author", document(item("a", "123.45", null))).andExpect(status().isOk())
                .andExpect(jsonPath("$.changes[0].key.id").value("a"))
                .andExpect(jsonPath("$.changes[0].after.limit_month").doesNotExist())
                .andExpect(jsonPath("$.hidden_columns", contains("limit_month")));
        preview("admin", document(item("a", "123.45", null))).andExpect(status().isOk())
                .andExpect(jsonPath("$.changes[0].after.limit_month").value(123.45))
                .andExpect(jsonPath("$.hidden_columns").doesNotExist());
    }

    @Test
    void dryRunIsRefusedForRowConfinedCaller() throws Exception {
        grant("author", "\"privileges\":[\"read\",\"write\"],\"rows\":{\"where\":\"origin = 'admin'\"}");
        preview("author", document(item("a", "1", null))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("row_policy_confined"));
    }

    // --- requests ------------------------------------------------------------------------------------------------------

    private ResultActions run(String role, String document, String more) throws Exception {
        return as(role, runnerPost(PATH + "/snapshot").content("{\"generation\":1" + more + ",\"document\":" + document + "}"));
    }

    private ResultActions preview(String role, String document) throws Exception {
        return as(role, runnerPost(PATH + "/snapshot/preview").content("{\"generation\":1,\"document\":" + document + "}"));
    }

    private static String confirming(ResultActions pending) throws Exception {
        final String body = pending.andExpect(jsonPath("$.outcome").value("pending")).andReturn().getResponse().getContentAsString();
        return ",\"confirm_digest\":\"" + JsonPath.read(body, "$.digest") + "\"";
    }

    private void grant(String role, String members) throws Exception {
        final Number generation = JsonPath.read(as("admin", get(ACCESS)).andReturn().getResponse().getContentAsString(), "$.generation");
        as("admin", put(ACCESS + "?role=" + role).content("{\"generation\":" + generation + "," + members + "}"))
                .andExpect(status().isOk());
    }

    private ResultActions as(String role, MockHttpServletRequestBuilder request) throws Exception {
        final String token = JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", role + "-user", "roles", List.of(role), "email", role + "@test"));
        return mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(token)).contentType(MediaType.APPLICATION_JSON));
    }
}
