package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.web.security.JwtTestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Catalog transfer authorization in {@code oidc} mode: per-table visibility on export with every column exported whatever
 * the caller's read-column policy, access exported and imported only on request and only with {@code TABLE_GRANT}, and
 * the gates import repeats because it calls the create services in-process.
 */
class CatalogTransferAuthIntegrationTest extends AbstractOidcAuthIntegrationTest {

    private static final String PLAIN = "cxa_plain";
    private static final String SECRET = "cxa_secret";
    private static final String HIDDEN = "cxa_hidden";
    private static final String LABELS = "cxa_plain_labels";
    private static final String COLUMNS = "cxa_columns";
    private static final String EXPORTER = "exporter";

    @BeforeEach
    void createTables() throws Exception {
        dropTables();
        table(PLAIN, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"}]");
        table(SECRET, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},"
                + "{\"source_name\":\"s\",\"name\":\"s\",\"type\":\"string\",\"sensitive\":true}]");
        table(HIDDEN, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"}]");
        for (final String table : List.of(PLAIN, SECRET)) {
            grant(table, EXPORTER, "get");
        }
    }

    @AfterEach
    void dropTables() throws Exception {
        for (final String table : List.of(LABELS, PLAIN, SECRET, HIDDEN, COLUMNS)) {
            mockMvc.perform(delete("/v1/tables/" + table).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())));
        }
    }

    @Test
    void exportIsGatedPerTableAndNeverCarriesGrants() throws Exception {
        export(caller(EXPORTER), PLAIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].access").doesNotExist());
        // A definition is a management representation: the sensitive column travels with its flag.
        export(caller(EXPORTER), SECRET)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].schema.columns[?(@.name == 's')].sensitive").value(true));
        export(caller(EXPORTER), HIDDEN)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"));
        // Read alone does not export a table; modify, implying get, does.
        grant(HIDDEN, EXPORTER, "read");
        export(caller(EXPORTER), HIDDEN).andExpect(status().isNotFound());
        grant(HIDDEN, EXPORTER, "modify");
        export(caller(EXPORTER), HIDDEN).andExpect(status().isOk());
        export(fullAdmin(), PLAIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access_omitted").doesNotExist())
                .andExpect(jsonPath("$.tables[0].access").doesNotExist());
    }

    @Test
    void exportCarriesPolicyHiddenAndSensitiveColumnsWhicheverTableComesFirst() throws Exception {
        table(COLUMNS, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},{\"source_name\":\"c\",\"name\":\"c\",\"type\":\"string\"},"
                + "{\"source_name\":\"s\",\"name\":\"s\",\"type\":\"string\",\"sensitive\":true}]");
        entry(COLUMNS, EXPORTER, "\"privileges\":[\"get\"],\"columns\":[\"k\"]");
        export(caller(EXPORTER), COLUMNS)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].schema.columns.length()").value(3));
        for (final List<String> order : List.of(List.of(SECRET, COLUMNS), List.of(COLUMNS, SECRET))) {
            send(post("/v1/catalog/export"), caller(EXPORTER), "{\"components\":[{\"type\":\"table\",\"name\":\"" + order.get(0) + "\"},"
                    + "{\"type\":\"table\",\"name\":\"" + order.get(1) + "\"}]}")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.tables[?(@.table.name == '" + COLUMNS + "')].schema.columns[*].name")
                            .value(org.hamcrest.Matchers.hasItems("k", "c", "s")));
        }

        // The bundle never carries access entries, row policies or column policies.
        final String bundle = export(fullAdmin(), COLUMNS).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(bundle).doesNotContain("column_policies").doesNotContain("row_policies").doesNotContain(EXPORTER);
    }

    @Test
    void importRepeatsTheDefineSchemaGate() throws Exception {
        final String bundle = export(fullAdmin(), PLAIN).andReturn().getResponse().getContentAsString();
        mockMvc.perform(delete("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNoContent());

        mockMvc.perform(multipart("/v1/catalog/import")
                        .file(new MockMultipartFile("file", "b.json", MediaType.APPLICATION_JSON_VALUE,
                                bundle.getBytes(StandardCharsets.UTF_8)))
                        .param("resolution_policy", "SKIP_IF_EXISTS")
                        .header(HttpHeaders.AUTHORIZATION, bearer(caller("importer"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));
        mockMvc.perform(get("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNotFound());
    }

    @Test
    void importPrevFollowsTheCallersVisibility() throws Exception {
        for (final String table : List.of(PLAIN, SECRET)) {
            grant(table, "importer", "get");
        }
        final String bundle = send(post("/v1/catalog/export"), fullAdmin(), "{\"components\":["
                + "{\"type\":\"table\",\"name\":\"" + PLAIN + "\"},{\"type\":\"table\",\"name\":\"" + SECRET + "\"},"
                + "{\"type\":\"table\",\"name\":\"" + HIDDEN + "\"}]}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        final String preview = mockMvc.perform(multipart("/v1/catalog/import/preview")
                        .file(new MockMultipartFile("file", "b.json", MediaType.APPLICATION_JSON_VALUE,
                                bundle.getBytes(StandardCharsets.UTF_8)))
                        .param("resolution_policy", "SKIP_IF_EXISTS")
                        .header(HttpHeaders.AUTHORIZATION, bearer(caller("importer"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        final Map<String, JsonNode> entries = new HashMap<>();
        JsonMapper.builder().build().readTree(preview).get("tables")
                .forEach(entry -> entries.put(entry.get("name").asString(), entry));
        // The comparison is of the full objects, whatever prev shows.
        entries.values().forEach(entry -> assertThat(entry.get("differs").asBoolean()).isFalse());
        final JsonNode plain = entries.get(PLAIN).get("prev");
        assertThat(plain.isObject()).isTrue();
        assertThat(plain.path("access").isMissingNode() || plain.path("access").isNull()).isTrue();
        final List<String> secretColumns = new ArrayList<>();
        entries.get(SECRET).get("prev").get("schema").get("columns")
                .forEach(col -> secretColumns.add(col.get("name").asString()));
        assertThat(secretColumns).contains("k", "s");
        final JsonNode hidden = entries.get(HIDDEN).path("prev");
        assertThat(hidden.isMissingNode() || hidden.isNull()).isTrue();
    }

    @Test
    void importPrevListsPolicyHiddenColumn() throws Exception {
        table(COLUMNS, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},{\"source_name\":\"a\",\"name\":\"a\",\"type\":\"string\"},"
                + "{\"source_name\":\"c\",\"name\":\"c\",\"type\":\"string\",\"sensitive\":true}]");
        entry(COLUMNS, "importer", "\"privileges\":[\"get\"],\"columns\":[\"a\",\"k\"]");
        final String bundle = export(fullAdmin(), COLUMNS).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        final String preview = mockMvc.perform(multipart("/v1/catalog/import/preview")
                        .file(new MockMultipartFile("file", "b.json", MediaType.APPLICATION_JSON_VALUE,
                                bundle.getBytes(StandardCharsets.UTF_8)))
                        .param("resolution_policy", "SKIP_IF_EXISTS")
                        .header(HttpHeaders.AUTHORIZATION, bearer(caller("importer"))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        final JsonNode entry = JsonMapper.builder().build().readTree(preview).get("tables").get(0);
        assertThat(entry.get("name").asString()).isEqualTo(COLUMNS);
        assertThat(entry.get("differs").asBoolean()).isFalse();
        final Map<String, Boolean> columns = new HashMap<>();
        entry.get("prev").get("schema").get("columns").forEach(col -> columns.put(col.get("name").asString(), col.path("sensitive").asBoolean()));
        assertThat(columns).containsEntry("a", false).containsEntry("k", false).containsEntry("c", true);
    }

    // --- OVERWRITE ----------------------------------------------------------------------------------------

    @Test
    void overwriteNeedsTableModifyOnTheUpdatedTable() throws Exception {
        final String bundle = withDescription(export(fullAdmin(), PLAIN).andReturn().getResponse().getContentAsString(),
                PLAIN, "upstream wording");

        upload("/v1/catalog/import", bundle, caller("importer"), "OVERWRITE", false)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TABLE_MODIFY")));
        assertThat(mockMvc.perform(get("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andReturn().getResponse().getContentAsString()).doesNotContain("upstream wording");

        grant(PLAIN, "importer", "get", "modify");
        upload("/v1/catalog/import", bundle, caller("importer"), "OVERWRITE", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].status").value("updated"));
        mockMvc.perform(get("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(jsonPath("$.description").value("upstream wording"));
    }

    @Test
    void overwriteRaisingSensitivityNeedsOnlyModify() throws Exception {
        grant(PLAIN, "importer", "modify");
        final ObjectNode bundle = (ObjectNode) JsonMapper.builder().build()
                .readTree(export(fullAdmin(), PLAIN).andReturn().getResponse().getContentAsString());
        ((ObjectNode) bundle.get("tables").get(0).get("schema").get("columns").get(0)).put("sensitive", true);

        upload("/v1/catalog/import", bundle.toString(), caller("importer"), "OVERWRITE", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].status").value("updated"));
        mockMvc.perform(get("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(jsonPath("$.columns[0].sensitive").value(true));
    }

    @Test
    void overwriteOfPipelineNeedsRegistryAdmin() throws Exception {
        labels();
        send(post("/v1/pipelines"), fullAdmin(), "{\"name\":\"cxa-labels-live\",\"kind\":\"enrich\",\"target\":\""
                + LABELS + "\"," + Transforms.sql().output("note", "lower('X')").member()
                + ",\"trigger\":{\"kind\":\"schedule\"}}").andExpect(status().isCreated());
        final ObjectNode bundle = (ObjectNode) JsonMapper.builder().build().readTree(send(post("/v1/catalog/export"), fullAdmin(),
                "{\"components\":[{\"type\":\"pipeline\",\"name\":\"cxa-labels-live\",\"dependencies\":false}]}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        ((ObjectNode) bundle.get("pipelines").get(0).get("pipeline").get("transform").get("outputs")).put("note", "lower('Y')");

        upload("/v1/catalog/import", bundle.toString(), caller("importer"), "OVERWRITE", false)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("REGISTRY_ADMIN")));
        upload("/v1/catalog/import", bundle.toString(), roles("importer", "author"), "OVERWRITE", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].status").value("updated"));
    }

    @Test
    void overwriteOfTableWithHiddenColumnIsAnUpdate() throws Exception {
        grant(SECRET, "importer", "get", "modify");
        final String exported = export(fullAdmin(), SECRET).andReturn().getResponse().getContentAsString();
        final String bundle = withDescription(exported, SECRET, "upstream wording");

        upload("/v1/catalog/import/preview", bundle, caller("importer"), "OVERWRITE", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].import_action").value("UPDATE"));
        upload("/v1/catalog/import", bundle, caller("importer"), "OVERWRITE", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].status").value("updated"));
        mockMvc.perform(get("/v1/tables/" + SECRET).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(jsonPath("$.description").value("upstream wording"));
        // A bundle equal to the target is a SKIP.
        upload("/v1/catalog/import/preview", bundle, caller("importer"), "OVERWRITE", false)
                .andExpect(jsonPath("$.tables[0].import_action").value("SKIP"));
    }

    @Test
    void previewShowsNothingOfTableTheCallerMayNotGet() throws Exception {
        final ObjectNode bundle = (ObjectNode) JsonMapper.builder().build()
                .readTree(export(fullAdmin(), SECRET).andReturn().getResponse().getContentAsString());
        final ArrayNode columns = (ArrayNode) bundle.get("tables").get(0).get("schema").get("columns");
        ((ObjectNode) columns.get(1)).put("type", "long");
        columns.addObject().put("source_name", "added").put("name", "added").put("type", "string");

        final String preview = upload("/v1/catalog/import/preview", bundle.toString(), caller("importer"), "SKIP_IF_EXISTS",
                false).andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].prev").doesNotExist())
                .andExpect(jsonPath("$.tables[0].changes").isEmpty())
                .andExpect(jsonPath("$.tables[0].not_applied").isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(preview).doesNotContain("STRING");

        // Under OVERWRITE a refused update still asks the update's privileges first.
        upload("/v1/catalog/import/preview", bundle.toString(), caller("importer"), "OVERWRITE", false)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TABLE_MODIFY")));
    }

    private static String withDescription(String bundle, String table, String description) throws Exception {
        final ObjectNode root = (ObjectNode) JsonMapper.builder().build().readTree(bundle);
        for (final JsonNode entry : root.get("tables")) {
            if (entry.get("table").get("name").asString().equals(table)) {
                ((ObjectNode) entry.get("table")).put("description", description);
            }
        }
        return root.toString();
    }

    /** An enrichment of {@code PLAIN} carrying one sensitive column; it takes no read-side grant of its own. */
    private void labels() throws Exception {
        send(post("/v1/tables"), fullAdmin(), "{\"name\":\"" + LABELS + "\",\"type\":\"enrichment\",\"source_table\":\"" + PLAIN + "\"}")
                .andExpect(status().isCreated());
        send(post("/v1/tables/" + LABELS + "/schema"), fullAdmin(), "{\"grain_key\":\"k\",\"columns\":["
                + "{\"source_name\":\"note\",\"name\":\"note\",\"type\":\"string\",\"sensitive\":true}]}")
                .andExpect(status().isOk());
    }

    @Test
    void exportOfEverythingIncludesEnrichmentsOfGettableSourcesWithEveryColumn() throws Exception {
        labels();
        mockMvc.perform(delete("/v1/tables/" + SECRET + "/access?role=" + EXPORTER).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNoContent());

        // The exporter may get PLAIN, so it gets PLAIN's enrichment too, sensitive column and flag included.
        send(post("/v1/catalog/export"), caller(EXPORTER), "{}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[*].table.name").value(org.hamcrest.Matchers.hasItems(PLAIN, LABELS)))
                .andExpect(jsonPath("$.tables[?(@.table.name == '" + LABELS + "')].schema.columns[0].sensitive").value(true));
    }

    @Test
    void importedEnrichmentOfGrantedSourceIsReadableAtOnce() throws Exception {
        labels();
        grant(PLAIN, "readers", "get", "read");
        final String bundle = export(fullAdmin(), LABELS).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(delete("/v1/tables/" + LABELS).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNoContent());

        mockMvc.perform(multipart("/v1/catalog/import")
                        .file(new MockMultipartFile("file", "b.json", MediaType.APPLICATION_JSON_VALUE,
                                bundle.getBytes(StandardCharsets.UTF_8)))
                        .param("resolution_policy", "SKIP_IF_EXISTS")
                        .header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isOk());

        mockMvc.perform(get("/v1/tables/" + LABELS).header(HttpHeaders.AUTHORIZATION, bearer(caller("readers"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions.read").value(true));
    }

    // --- access ---------------------------------------------------------------------------------------

    @Test
    void exportingAccessNeedsTableGrantBeforeTheSelection() throws Exception {
        final String withAccess = "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\"}],\"include_access\":true}";
        for (final String path : List.of("/v1/catalog/export", "/v1/catalog/export/preview")) {
            send(post(path), caller(EXPORTER), withAccess)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("forbidden"));
        }
        send(post("/v1/catalog/export"), caller(EXPORTER),
                "{\"components\":[{\"type\":\"pipeline\",\"name\":\"does_not_exist\"}],\"include_access\":true}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));
        send(post("/v1/catalog/export"), roles(EXPORTER, "granter"), withAccess)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access." + PLAIN + "." + EXPORTER + ".privileges[0]").value("get"));
        // Without the flag nothing about access changes.
        export(caller(EXPORTER), PLAIN).andExpect(status().isOk()).andExpect(jsonPath("$.access").doesNotExist());
    }

    @Test
    void importingAccessNeedsTableGrantBeforeTheCollisionCheck() throws Exception {
        final String bundle = send(post("/v1/catalog/export"), fullAdmin(),
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\"}],\"include_access\":true}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        for (final String path : List.of("/v1/catalog/import", "/v1/catalog/import/preview")) {
            upload(path, bundle, caller("importer"), "FAIL_IF_EXISTS", true)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("forbidden"));
        }
        upload("/v1/catalog/import", bundle, caller("importer"), "FAIL_IF_EXISTS", false)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("catalog_import_conflict"));
        // An access-only import still needs the endpoint's TABLE_CREATE.
        upload("/v1/catalog/import/preview", bundle, caller("granter"), "SKIP_IF_EXISTS", true)
                .andExpect(status().isForbidden());
        upload("/v1/catalog/import/preview", bundle, roles("importer", "granter"), "SKIP_IF_EXISTS", true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access[0].role").value(EXPORTER))
                .andExpect(jsonPath("$.access[0].import_action").value("SKIP"));
    }

    @Test
    void anEarlierVersionsAccessIsRefusedBeforeTheTableGrantCheck() throws Exception {
        final ObjectNode bundle = (ObjectNode) JsonMapper.builder().build().readTree(send(post("/v1/catalog/export"), fullAdmin(),
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\"}],\"include_access\":true}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(bundle.get("access").isObject()).as("the bundle carries access").isTrue();
        bundle.put("format_version", 4);

        // The refusal is part of parsing, so a caller without TABLE_GRANT is told the version, not 403.
        for (final String path : List.of("/v1/catalog/import", "/v1/catalog/import/preview")) {
            upload(path, bundle.toString(), caller("importer"), "SKIP_IF_EXISTS", true)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("validation_error"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("format_version 4")));
        }
    }

    @Test
    void importingAccessChecksTableGrantBeforeTheObjectGates() throws Exception {
        final String bundle = send(post("/v1/catalog/export"), fullAdmin(),
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\"}],\"include_access\":true}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(delete("/v1/tables/" + PLAIN).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNoContent());

        // `importer` lacks both TABLE_GRANT and the TABLE_MODIFY that creating the table needs: the message names the first.
        for (final String path : List.of("/v1/catalog/import", "/v1/catalog/import/preview")) {
            upload(path, bundle, caller("importer"), "SKIP_IF_EXISTS", true)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("forbidden"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TABLE_GRANT")));
            upload(path, bundle, caller("importer"), "SKIP_IF_EXISTS", false)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("TABLE_MODIFY")));
        }
    }

    @Test
    void anImportedRowPolicyThatConfinesTheImporterIsReportedAtArmTime() throws Exception {
        send(post("/v1/pipelines"), fullAdmin(), "{\"name\":\"cxa-draft\",\"kind\":\"aggregate\",\"target\":\"" + HIDDEN + "\","
                + "\"inputs\":[\"" + PLAIN + "\"]}")
                .andExpect(status().isCreated());
        final String exported = send(post("/v1/catalog/export"), fullAdmin(),
                "{\"components\":[{\"type\":\"pipeline\",\"name\":\"cxa-draft\"}],\"include_access\":true}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        mockMvc.perform(delete("/v1/pipelines/cxa-draft").header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isNoContent());
        final ObjectNode bundle = (ObjectNode) JsonMapper.builder().build()
                .readTree(exported);
        // `registry` reads globally, so only a row policy of its own confines it.
        ((ObjectNode) bundle.get("access").get(PLAIN)).set("registry", JsonMapper.builder().build()
                .readTree("{\"privileges\":[\"read\"],\"rows\":{\"where\":\"k = 'x'\"},\"columns\":{\"selector\":\"all\"}}"));
        final String importer = roles("registry", "importer", "granter");

        upload("/v1/catalog/import/preview", bundle.toString(), importer, "SKIP_IF_EXISTS", true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].armable").value(false))
                .andExpect(jsonPath("$.pipelines[0].arm_problems[*]").value(org.hamcrest.Matchers.hasItem(
                        org.hamcrest.Matchers.containsString("a row policy confines the caller's reads of table '" + PLAIN + "'"))));
        // When another entry fails, none is applied: arming judges the target without the bundle's access.
        ((ObjectNode) bundle.get("access").get(PLAIN)).set("*", JsonMapper.builder().build().readTree("{\"privileges\":[\"write\"]}"));
        upload("/v1/catalog/import/preview", bundle.toString(), importer, "SKIP_IF_EXISTS", true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.access[?(@.role == '*')].import_action").value(org.hamcrest.Matchers.hasItem("FAIL")))
                .andExpect(jsonPath("$.access[*].ineffective_grants[*]").isEmpty())
                .andExpect(jsonPath("$.pipelines[0].arm_problems[*]").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("row policy")))));
        upload("/v1/catalog/import/preview", bundle.toString(), importer, "SKIP_IF_EXISTS", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelines[0].arm_problems[*]").value(org.hamcrest.Matchers.everyItem(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("row policy")))));
    }

    @Test
    void selectorsKeepTheirAuthorizationOrder() throws Exception {
        // A pipeline alone needs no get on what it reads or targets: a read already shows its whole declaration.
        send(post("/v1/pipelines"), fullAdmin(), "{\"name\":\"cxa-alone\",\"kind\":\"aggregate\",\"target\":\"" + HIDDEN + "\","
                + "\"inputs\":[\"" + PLAIN + "\"]}")
                .andExpect(status().isCreated());
        try {
            send(post("/v1/catalog/export"), caller(EXPORTER), "{\"components\":[{\"type\":\"pipeline\",\"name\":\"cxa-alone\"}]}")
                    .andExpect(status().isNotFound());
            send(post("/v1/catalog/export"), caller(EXPORTER),
                    "{\"components\":[{\"type\":\"pipeline\",\"name\":\"cxa-alone\",\"dependencies\":false}]}")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.pipelines[0].pipeline.name").value("cxa-alone"));
        } finally {
            mockMvc.perform(delete("/v1/pipelines/cxa-alone").header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())));
        }

        // A column policy hiding a column refuses neither a whole-table export nor an access-only one.
        table(COLUMNS, "[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},{\"source_name\":\"c\",\"name\":\"c\",\"type\":\"string\"}]");
        entry(COLUMNS, EXPORTER, "\"privileges\":[\"get\"],\"columns\":[\"k\"]");
        final String granting = roles(EXPORTER, "granter");
        send(post("/v1/catalog/export"), granting,
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + COLUMNS + "\"}],\"include_access\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[0].schema.columns.length()").value(2));
        send(post("/v1/catalog/export"), granting,
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + COLUMNS + "\",\"access_only\":true}],\"include_access\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables").isEmpty())
                .andExpect(jsonPath("$.access." + COLUMNS + "." + EXPORTER + ".columns[*]").value(org.hamcrest.Matchers.contains("k")));

        // A malformed selector is refused while the body is read, before REGISTRY_READ; an access selector without
        // include_access only after it.
        send(post("/v1/catalog/export"), caller("importer"), "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\",\"roles\":[]}]}")
                .andExpect(status().isBadRequest());
        send(post("/v1/catalog/export"), caller("importer"),
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\",\"access_only\":true}]}")
                .andExpect(status().isForbidden());
        // One object selected two ways with access still needs TABLE_GRANT first.
        send(post("/v1/catalog/export"), caller(EXPORTER), "{\"components\":[{\"type\":\"table\",\"name\":\"" + PLAIN + "\"},"
                + "{\"type\":\"table\",\"name\":\"" + PLAIN + "\",\"access_only\":true}],\"include_access\":true}")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("forbidden"));
        // A table the caller may not get is a 404 that names no role.
        send(post("/v1/catalog/export"), granting, "{\"components\":[{\"type\":\"table\",\"name\":\"" + HIDDEN
                + "\",\"access_only\":true,\"roles\":[\"does-not-exist\"]}],\"include_access\":true}")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("does-not-exist"))));
    }

    private ResultActions upload(String path, String bundle, String token, String policy, boolean includeAccess) throws Exception {
        return mockMvc.perform(multipart(path)
                .file(new MockMultipartFile("file", "b.json", MediaType.APPLICATION_JSON_VALUE, bundle.getBytes(StandardCharsets.UTF_8)))
                .param("resolution_policy", policy)
                .param("include_access", String.valueOf(includeAccess))
                .header(HttpHeaders.AUTHORIZATION, bearer(token)));
    }

    /** A caller on the full issuer carrying {@code roles}, so holding their mappings together. */
    private static String roles(String... roles) {
        return JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", String.join("-", roles) + "-user", "roles", List.of(roles), "email", "multi@test"));
    }

    private void table(String name, String columns) throws Exception {
        send(post("/v1/tables"), fullAdmin(), "{\"name\":\"" + name + "\",\"type\":\"source\"}")
                .andExpect(status().isCreated());
        send(post("/v1/tables/" + name + "/schema"), fullAdmin(), "{\"columns\":" + columns + ",\"ordering_key\":[\"k\"]}")
                .andExpect(status().isOk());
    }

    /** Replaces {@code role}'s entry on {@code table} with {@code privileges} (a read under {@code non_sensitive}), at the table's current generation. */
    private void grant(String table, String role, String... privileges) throws Exception {
        final String keys = "\"privileges\":[\"" + String.join("\",\"", privileges) + "\"]";
        entry(table, role, List.of(privileges).contains("read") ? keys + ",\"columns\":{\"selector\":\"non_sensitive\"}" : keys);
    }

    /** Replaces {@code role}'s whole entry on {@code table} with {@code members}, at the table's current generation. */
    private void entry(String table, String role, String members) throws Exception {
        final String access = mockMvc.perform(get("/v1/tables/" + table + "/access").header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        send(put("/v1/tables/" + table + "/access?role=" + role), fullAdmin(),
                "{\"generation\":" + JsonMapper.builder().build().readTree(access).get("generation").asLong() + "," + members + "}")
                .andExpect(status().isOk());
    }

    private ResultActions export(String token, String table) throws Exception {
        return send(post("/v1/catalog/export"), token,
                "{\"components\":[{\"type\":\"table\",\"name\":\"" + table + "\"}]}");
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        return mockMvc.perform(request.header(HttpHeaders.AUTHORIZATION, bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String fullAdmin() {
        return JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", "full-user", "roles", List.of("admin"), "email", "full@test"));
    }

    /** A caller on the full issuer holding only {@code role}'s mapping, plus whatever tables grant that role. */
    private static String caller(String role) {
        return JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", role + "-user", "roles", List.of(role), "email", role + "@test"));
    }
}
