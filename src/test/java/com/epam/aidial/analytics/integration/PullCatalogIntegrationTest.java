package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A {@code pull} pipeline through catalog export and import (capability {@code catalog-export-import}). */
class PullCatalogIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String TARGET = "pc_budgets";
    private static final String PIPELINE = "pc-budgets-pull";
    private static final String PATH = "/v1/pipelines/" + PIPELINE;

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JsonMapper json;

    @BeforeEach
    void setUp() throws Exception {
        forget();
        PullFixtures.allow(mockMvc);
        PullFixtures.historyTable(mockMvc, TARGET);
        PullFixtures.register(mockMvc, PIPELINE, TARGET, PullFixtures.DECLARATION);
        PullFixtures.enable(mockMvc, PIPELINE);
    }

    @AfterEach
    void forget() throws Exception {
        mockMvc.perform(delete(PATH));
        mockMvc.perform(delete("/v1/tables/" + TARGET));
        jdbc.update("DELETE FROM pipeline_aud WHERE name = ?", PIPELINE);
        jdbc.update("DELETE FROM column_mapping_aud WHERE table_name = ?", TARGET);
        jdbc.update("DELETE FROM table_definition_aud WHERE name = ?", TARGET);
        jdbc.update("DELETE FROM instance_setting");
    }

    @Test
    void roundTripRecreatesThePipelineDisabled() throws Exception {
        final ObjectNode bundle = export();
        assertThat(bundle.get("format_version").asInt()).isEqualTo(5);
        assertThat(bundle.get("tables").get(0).get("table").get("name").asString()).isEqualTo(TARGET);
        final JsonNode before = declaration();
        forget();

        // No pull-sources on this target yet.
        importCall("/v1/catalog/import/preview", bundle, "FAIL_IF_EXISTS").andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].import_action").value("CREATE"))
                .andExpect(jsonPath("$.pipelines[0].armable").value(false))
                .andExpect(jsonPath("$.pipelines[0].arm_problems", hasItem(containsString("pull-sources"))));
        PullFixtures.allow(mockMvc);
        importCall("/v1/catalog/import", bundle, "FAIL_IF_EXISTS").andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("completed"))
                .andExpect(jsonPath("$.pipelines[0].armable").value(true))
                .andExpect(jsonPath("$.env_specific[*].field",
                        containsInAnyOrder("trigger.cron", "source.connection", "source.as_of.max_age")));

        assertThat(declaration()).isEqualTo(before);
        mockMvc.perform(get(PATH)).andExpect(jsonPath("$.enabled").value(false));
        PullFixtures.enable(mockMvc, PIPELINE);
    }

    @Test
    void overwriteDisablesRedeclaresAndConverges() throws Exception {
        final ObjectNode bundle = export();
        final ObjectNode declaration = (ObjectNode) bundle.get("pipelines").get(0).get("pipeline");

        // Leaving a target column unmapped would stop a running pipeline for good, so the import is refused.
        final ObjectNode unarmable = bundle.deepCopy();
        ((ObjectNode) unarmable.get("pipelines").get(0).get("pipeline")).withArray("columns").remove(2);
        importCall("/v1/catalog/import", unarmable, "OVERWRITE").andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("catalog_import_invalid"));

        ((ObjectNode) declaration.get("columns").get(2)).put("source", "limits.day");
        final ObjectNode source = (ObjectNode) declaration.get("source");
        source.put("connection", "other-core").put("confirm_after", "150s");
        ((ObjectNode) source.get("as_of")).put("max_age", "5m");

        importCall("/v1/catalog/import", bundle, "OVERWRITE").andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].import_action").value("UPDATE"))
                .andExpect(jsonPath("$.pipelines[0].changes[*].op", contains("disable", "redeclare")))
                .andExpect(jsonPath("$.pipelines[0].changes[1].fields", contains("columns")))
                .andExpect(jsonPath("$.pipelines[0].effects[*].kind", contains("generation_bump", "rearm_required")))
                .andExpect(jsonPath("$.env_specific[?(@.field == 'source.connection')].kept", contains(true)))
                .andExpect(jsonPath("$.env_specific[?(@.field == 'source.connection')].target_value", contains("dial-core")));
        mockMvc.perform(get(PATH)).andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.generation").value(2))
                .andExpect(jsonPath("$.columns[2].source").value("limits.day")).andExpect(jsonPath("$.source.connection").value("dial-core"))
                .andExpect(jsonPath("$.source.as_of.max_age").value("3m"));

        importCall("/v1/catalog/import", bundle, "OVERWRITE").andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].import_action").value("SKIP"));
        mockMvc.perform(get(PATH)).andExpect(jsonPath("$.generation").value(2));
    }

    @Test
    void recommendedCatalogStillImports() throws Exception {
        final ObjectNode bundle = (ObjectNode) json.readTree(Files.readString(Path.of("docs/recommended-catalog/adas-catalog.json")));
        assertThat(bundle.get("format_version").asInt()).isEqualTo(4);
        importCall("/v1/catalog/import/preview", bundle, "SKIP_IF_EXISTS").andExpect(status().isOk())
                .andExpect(jsonPath("$.validation_errors").isEmpty())
                .andExpect(jsonPath("$.pipelines[?(@.import_action == 'FAIL')]").isEmpty());
    }

    private ObjectNode export() throws Exception {
        return (ObjectNode) json.readTree(mockMvc.perform(post("/v1/catalog/export").contentType(MediaType.APPLICATION_JSON)
                .content("{\"components\":[{\"type\":\"pipeline\",\"name\":\"" + PIPELINE + "\"}]}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private ResultActions importCall(String path, ObjectNode bundle, String policy) throws Exception {
        return mockMvc.perform(multipart(path).file(new MockMultipartFile("file", "bundle.json",
                MediaType.APPLICATION_JSON_VALUE, bundle.toString().getBytes(StandardCharsets.UTF_8)))
                .param("resolution_policy", policy));
    }

    private JsonNode declaration() throws Exception {
        final ObjectNode read = (ObjectNode) json.readTree(mockMvc.perform(get(PATH)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        return read.remove(List.of("created_at", "updated_at", "enabled", "generation", "state"));
    }
}
