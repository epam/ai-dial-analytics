package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.clickhouse.ClickHouseDdlExecutor;
import com.epam.aidial.analytics.clickhouse.ClickHouseTableInspector;
import com.epam.aidial.analytics.clickhouse.DdlExecutor;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.TableNotFoundException;
import com.epam.aidial.analytics.service.table.ColumnInput;
import com.epam.aidial.analytics.service.table.DefineSchemaInput;
import com.epam.aidial.analytics.service.table.TableSchemaCreationService;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Draft schemas end to end: {@code PUT /v1/tables/{name}/schema} stores a schema, incomplete ones included, for a table
 * that is not materialized, creates nothing in ClickHouse, and leaves publishing to {@code POST} on the same path.
 */
class TableDraftSchemaIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final String TABLE = "draft_probe";
    private static final String LABELS = "draft_probe_labels";
    private static final String ID = column("event_id", "string");
    private static final String SEEN = column("seen_at", "timestamp");
    private static final String NOTE = column("note", "string");

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TableSchemaCreationService schemas;
    @Autowired
    private ClickHouseDdlExecutor ddl;
    @Autowired
    private ClickHouseTableInspector inspector;

    @AfterEach
    void dropTables() throws Exception {
        mockMvc.perform(delete("/v1/tables/" + LABELS));
        mockMvc.perform(delete("/v1/tables/" + TABLE));
    }

    @Test
    void sourceDraftIsSavedReadBackAndStaysOutOfClickHouseAndQueries() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "," + SEEN + "],\"ordering_key\":[\"event_id\"]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pending"));

        read(TABLE).andExpect(jsonPath("$.columns[*].name", contains("event_id", "seen_at")))
                .andExpect(jsonPath("$.ordering_key", contains("event_id")))
                .andExpect(jsonPath("$.status").value("pending"));
        mockMvc.perform(get("/v1/tables"))
                .andExpect(jsonPath("$.tables[?(@.name=='" + TABLE + "')].column_count").value(2));
        assertThat(physicalColumns(TABLE)).isEmpty();
        mockMvc.perform(get("/v1/queries/entities")).andExpect(jsonPath("$[*].name", not(hasItem(TABLE))));
        send(post("/v1/tables/" + TABLE + "/rows"), "{\"rows\":[{\"event_id\":\"e1\",\"seen_at\":1}]}")
                .andExpect(status().isConflict());
        send(post("/v1/catalog/export"), "{}")
                .andExpect(jsonPath("$.skipped[?(@.name == '" + TABLE + "')].reason").value(hasItem("pending")));
    }

    @Test
    void secondSaveReplacesTheWholeDraft() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "," + SEEN + "],\"ordering_key\":[\"event_id\"],"
                + "\"partition_by\":{\"column\":\"seen_at\",\"granularity\":\"month\"},"
                + "\"ttl\":{\"column\":\"seen_at\",\"interval\":6,\"unit\":\"month\"},"
                + "\"identity_column\":\"event_id\",\"version_column\":\"seen_at\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partition_by.column").value("seen_at"))
                .andExpect(jsonPath("$.ttl.interval").value(6))
                .andExpect(jsonPath("$.identity_column").value("event_id"));

        save(TABLE, "{\"columns\":[" + column("event_id", "long") + "]}").andExpect(status().isOk());

        read(TABLE).andExpect(jsonPath("$.columns", hasSize(1)))
                .andExpect(jsonPath("$.columns[0].type").value("long"))
                .andExpect(jsonPath("$.ordering_key", empty()))
                .andExpect(jsonPath("$.partition_by").doesNotExist())
                .andExpect(jsonPath("$.ttl").doesNotExist())
                .andExpect(jsonPath("$.identity_column").doesNotExist())
                .andExpect(jsonPath("$.version_column").doesNotExist());
    }

    @Test
    void enrichmentDraftReadsBackAsSentAndPublishAddsTheProvenance() throws Exception {
        IntegrationTables.source(mockMvc, TABLE, "[" + ID + "," + NOTE + "]", "[\"event_id\"]");
        createEnrichment();
        final String schema = "{\"grain_key\":\"event_id\",\"columns\":[" + column("label", "string") + "]}";
        save(LABELS, schema).andExpect(status().isOk());
        read(LABELS).andExpect(jsonPath("$.columns[*].name", contains("label")))
                .andExpect(jsonPath("$.grain.grain_key").value("event_id"));
        mockMvc.perform(get("/v1/queries/entities/schema/" + TABLE))
                .andExpect(jsonPath("$.fields[*].name", contains("event_id", "note")));

        publish(LABELS, schema).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.columns[0].name").value("label"))
                .andExpect(jsonPath("$.columns", hasSize(6)));
    }

    @Test
    void incompleteDraftsAreSavedButNotPublished() throws Exception {
        createSource();
        final String keyless = "{\"columns\":[" + ID + "]}";
        save(TABLE, keyless).andExpect(status().isOk());
        unprocessable(publish(TABLE, keyless), "ordering_key");
        save(TABLE, "{}").andExpect(status().isOk());
        unprocessable(publish(TABLE, "{}"), "column");
        read(TABLE).andExpect(jsonPath("$.status").value("pending")).andExpect(jsonPath("$.columns", empty()));

        publish(TABLE, "{\"columns\":[" + ID + "],\"ordering_key\":[\"event_id\"]}").andExpect(status().isOk());
        createEnrichment();
        final String grainless = "{\"columns\":[" + column("label", "string") + "]}";
        save(LABELS, grainless).andExpect(status().isOk());
        unprocessable(publish(LABELS, grainless), "grain_key");
        read(LABELS).andExpect(jsonPath("$.columns[*].name", contains("label")));
    }

    @Test
    void invalidDraftIsRefusedAndTheStoredOneKept() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + NOTE + "]}").andExpect(status().isOk());
        for (final String member : List.of("\"ordering_key\":[\"gone\"]",
                "\"partition_by\":{\"column\":\"gone\",\"granularity\":\"month\"}",
                "\"ttl\":{\"column\":\"gone\",\"interval\":6,\"unit\":\"month\"}",
                "\"identity_column\":\"gone\"", "\"version_column\":\"gone\"")) {
            unprocessable(save(TABLE, "{\"columns\":[" + ID + "]," + member + "}"), "gone");
        }
        unprocessable(save(TABLE, "{\"columns\":[" + ID + "," + ID + "]}"), "event_id");
        unprocessable(save(TABLE, "{\"columns\":[" + column("EventId", "string") + "]}"), "EventId");
        unprocessable(save(TABLE, "{\"columns\":[" + ID + "],\"write\":\"append\"}"), "write");
        read(TABLE).andExpect(jsonPath("$.columns[*].name", contains("note")));
    }

    @Test
    void enrichmentDraftIsJudgedAgainstItsSourceAsItIsNow() throws Exception {
        IntegrationTables.source(mockMvc, TABLE, "[" + ID + "," + column("region_id", "string") + "]", "[\"event_id\"]");
        createEnrichment();
        final String schema = "{\"grain_key\":\"region_id\",\"columns\":[" + column("label", "string") + "]}";
        save(LABELS, schema).andExpect(status().isOk());
        unprocessable(save(LABELS, "{\"identity_column\":\"label\"}"), "identity_column");
        unprocessable(save(LABELS, "{\"partition_by\":{\"column\":\"label\",\"granularity\":\"month\"}}"), "partition_by");

        send(patch("/v1/tables/" + TABLE + "/schema"), "{\"drop\":[\"region_id\"]}").andExpect(status().isOk());
        unprocessable(save(LABELS, schema), "region_id");
        unprocessable(publish(LABELS, schema), "region_id");
    }

    @Test
    void enrichmentIsDraftedButNotPublishedOverDraftSource() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "],\"ordering_key\":[\"event_id\"]}").andExpect(status().isOk());
        createEnrichment();
        final String schema = "{\"grain_key\":\"event_id\",\"columns\":[" + column("label", "string") + "]}";
        save(LABELS, schema).andExpect(status().isOk());
        publish(LABELS, schema).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"))
                .andExpect(jsonPath("$.message").value(containsString(TABLE)));

        publish(TABLE, "{\"columns\":[" + ID + "],\"ordering_key\":[\"event_id\"]}").andExpect(status().isOk());
        publish(LABELS, schema).andExpect(status().isOk());
    }

    @Test
    void materializedUnknownAndSystemTablesTakeNoDraft() throws Exception {
        IntegrationTables.source(mockMvc, TABLE, "[" + ID + "]", "[\"event_id\"]");
        save(TABLE, "{\"columns\":[" + NOTE + "]}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("conflict"));
        read(TABLE).andExpect(jsonPath("$.columns[*].name", contains("event_id")));
        save("draft_probe_absent", "{}").andExpect(status().isNotFound()).andExpect(jsonPath("$.error").value("not_found"));

        final String refusal = send(put("/v1/tables/dial_usage_log"), "{\"description\":\"x\"}")
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        final String code = com.jayway.jsonpath.JsonPath.read(refusal, "$.error");
        save("dial_usage_log", "{}").andExpect(status().isConflict()).andExpect(jsonPath("$.error").value(code));
    }

    @Test
    void publishReplacesTheDraftRatherThanMergingIt() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "," + SEEN + "," + NOTE + "],\"identity_column\":\"event_id\","
                + "\"version_column\":\"seen_at\"}").andExpect(status().isOk());
        publish(TABLE, "{\"columns\":[" + ID + "," + SEEN + "],\"ordering_key\":[\"event_id\"]}")
                .andExpect(status().isOk());
        read(TABLE).andExpect(jsonPath("$.columns[*].name", contains("event_id", "seen_at")))
                .andExpect(jsonPath("$.identity_column").doesNotExist())
                .andExpect(jsonPath("$.version_column").doesNotExist());
        assertThat(physicalColumns(TABLE)).containsExactly("event_id", "seen_at");
    }

    @Test
    void failedPublishCanBeCorrectedInTheDraftAndRetried() throws Exception {
        createSource();
        final DdlExecutor failing = sql -> {
            if (sql.startsWith("CREATE")) {
                throw new ClickHouseQueryException("rejected", null);
            }
            ddl.execute(sql);
        };
        assertThatThrownBy(() -> schemas.defineSchema(TABLE, schema("event_id", "note"), failing))
                .isInstanceOf(ClickHouseQueryException.class);
        save(TABLE, "{\"columns\":[" + ID + "]}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("failed"));
        publish(TABLE, "{\"columns\":[" + ID + "],\"ordering_key\":[\"event_id\"]}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("active"));
    }

    /** The save lands once the CREATE ran and before the status flip, where the publish holds no lock. */
    @Test
    void draftSavedWhileTheTableIsBeingCreatedDoesNotReachTheCatalog() throws Exception {
        createSource();
        final DdlExecutor interleaved = sql -> {
            ddl.execute(sql);
            try {
                save(TABLE, "{\"columns\":[" + ID + "," + SEEN + "],\"ordering_key\":[\"seen_at\"]}").andExpect(status().isOk());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        schemas.defineSchema(TABLE, schema("event_id", "note"), interleaved);

        read(TABLE).andExpect(jsonPath("$.status").value("active"))
                .andExpect(jsonPath("$.columns[*].name", contains("event_id", "note")))
                .andExpect(jsonPath("$.ordering_key", contains("event_id")));
        assertThat(physicalColumns(TABLE)).containsExactly("event_id", "note");
    }

    @Test
    void tableDeletedWhileItIsBeingCreatedLeavesNothingInClickHouse() throws Exception {
        createSource();
        final DdlExecutor interleaved = sql -> {
            if (sql.startsWith("CREATE")) {
                try {
                    mockMvc.perform(delete("/v1/tables/" + TABLE)).andExpect(status().is2xxSuccessful());
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            ddl.execute(sql);
        };
        assertThatThrownBy(() -> schemas.defineSchema(TABLE, schema("event_id"), interleaved))
                .isInstanceOf(TableNotFoundException.class);
        assertThat(physicalColumns(TABLE)).isEmpty();
    }

    /** The key a rollup groups by is its target's published one, not the one a draft held when the pipeline was written. */
    @Test
    void aggregatePipelineTakesItsGroupKeyFromThePublishedTargetOnly() throws Exception {
        send(post("/v1/tables"), "{\"name\":\"" + TABLE + "\",\"type\":\"source\",\"write\":\"upsert_by_key\"}")
                .andExpect(status().isCreated());
        final String calls = column("call_count", "long");
        save(TABLE, "{\"columns\":[" + column("deployment", "string") + "," + calls + "],\"ordering_key\":[\"deployment\"]}")
                .andExpect(status().isOk());
        // Deleted with its target.
        send(post("/v1/pipelines"), "{\"name\":\"draft-probe-rollup\",\"kind\":\"aggregate\",\"target\":\"" + TABLE + "\","
                + "\"inputs\":[\"dial_usage_log\"],\"measures\":[{\"name\":\"call_count\",\"fn\":\"count\"}],"
                + "\"trigger\":{\"kind\":\"schedule\",\"cron\":\"0 0 * * * *\"}}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.group_by").doesNotExist());

        publish(TABLE, "{\"columns\":[" + column("project_id", "string") + "," + calls + "],\"ordering_key\":[\"project_id\"]}")
                .andExpect(status().isOk());
        send(patch("/v1/pipelines/draft-probe-rollup"), "{\"enabled\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.group_by[*].column", contains("project_id")));
    }

    @Test
    void draftCannotDropColumnPolicyNeedsAndPrunesOneItDoesNot() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "," + NOTE + "]}").andExpect(status().isOk());
        final String withoutNote = "{\"columns\":[" + ID + "]}";

        entry(0, "\"columns\":{\"selector\":\"all\"},\"rows\":{\"filter\":{\"op\":\"eq\",\"args\":[{\"type\":\"field\",\"name\":\"note\"},"
                + "{\"type\":\"value\",\"value_type\":\"string\",\"value\":\"x\"}]}}");
        save(TABLE, withoutNote).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("column_in_row_policy"));
        entry(1, "\"columns\":[\"note\"]");
        save(TABLE, withoutNote).andExpect(status().isConflict()).andExpect(jsonPath("$.error").value("column_in_column_policy"));
        read(TABLE).andExpect(jsonPath("$.columns[*].name", contains("event_id", "note")));

        entry(2, "\"columns\":[\"event_id\",\"note\"]");
        save(TABLE, withoutNote).andExpect(status().isOk());
        mockMvc.perform(get("/v1/tables/" + TABLE + "/access")).andExpect(jsonPath("$.roles.x.columns", contains("event_id")));
    }

    @Test
    void draftSaveIsAuditedAsOneRevision() throws Exception {
        createSource();
        save(TABLE, "{\"columns\":[" + ID + "]}").andExpect(status().isOk());
        save(TABLE, "{\"columns\":[" + ID + "," + NOTE + "]}").andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT source_name || ':' || revtype FROM column_mapping_aud WHERE table_name = ? AND rev = "
                + "(SELECT max(rev) FROM column_mapping_aud WHERE table_name = ?) ORDER BY source_name", String.class, TABLE, TABLE))
                .containsExactly("event_id:1", "note:0");
    }

    // --- helpers -------------------------------------------------------------------------------------

    private static String column(String name, String type) {
        return "{\"source_name\":\"" + name + "\",\"name\":\"" + name + "\",\"type\":\"" + type + "\"}";
    }

    private static DefineSchemaInput schema(String... columns) {
        return new DefineSchemaInput(Stream.of(columns).map(name -> new ColumnInput(name, name, QueryFieldType.STRING, null, null,
                null, null, null, null, false, false)).toList(), List.of(columns[0]), null, null, null, null, null);
    }

    private void createSource() throws Exception {
        send(post("/v1/tables"), "{\"name\":\"" + TABLE + "\",\"type\":\"source\"}").andExpect(status().isCreated());
    }

    private void createEnrichment() throws Exception {
        send(post("/v1/tables"), "{\"name\":\"" + LABELS + "\",\"type\":\"enrichment\",\"source_table\":\"" + TABLE + "\"}")
                .andExpect(status().isCreated());
    }

    private void entry(long generation, String members) throws Exception {
        send(put("/v1/tables/" + TABLE + "/access?role=x"), "{\"generation\":" + generation + ",\"privileges\":[\"read\"]," + members + "}")
                .andExpect(status().isOk());
    }

    private ResultActions save(String table, String body) throws Exception {
        return send(put("/v1/tables/" + table + "/schema"), body);
    }

    private ResultActions publish(String table, String body) throws Exception {
        return send(post("/v1/tables/" + table + "/schema"), body);
    }

    private ResultActions read(String table) throws Exception {
        return mockMvc.perform(get("/v1/tables/" + table)).andExpect(status().isOk());
    }

    private ResultActions send(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static void unprocessable(ResultActions result, String named) throws Exception {
        result.andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("validation_error"))
                .andExpect(jsonPath("$.message").value(containsString(named)));
    }

    private List<String> physicalColumns(String table) {
        return inspector.exists(table) ? List.copyOf(inspector.columnTypes(table).keySet()) : List.of();
    }
}
