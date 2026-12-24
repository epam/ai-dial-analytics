package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.web.security.JwtTestTokens;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;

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
 * Sensitivity classification end to end, in {@code oidc} mode, for callers authorized <b>only</b> by a table's entries:
 * their raw roles map to no privilege, so nothing global can mask the rule.
 *
 * <p>There is no sensitivity clearance. The management surface shows every column, sensitive ones included, to a caller
 * that may get the table; classifying a column needs {@code TABLE_MODIFY} alone; and which columns a reader's queries see
 * is its read-column policy: {@code owners} read with {@code all}, {@code analysts} with {@code non_sensitive}, and
 * {@code stewards} hold {@code modify} and no read.
 */
class SensitiveClassificationIntegrationTest extends AbstractOidcAuthIntegrationTest {

    private static final String BASE = "/v1/tables";
    private static final String TABLE = "classification_probe";
    private static final String OWNERS = "classification-owners";
    private static final String ANALYSTS = "classification-analysts";
    private static final String STEWARDS = "classification-stewards";

    @BeforeEach
    void createDelegatedTable() throws Exception {
        perform(post(BASE), fullAdmin(),
                "{\"name\":\"" + TABLE + "\",\"description\":\"classification probe\",\"type\":\"source\"}")
                .andExpect(status().isCreated());
        perform(post(BASE + "/" + TABLE + "/schema"), fullAdmin(),
                "{\"columns\":[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},"
                        + "{\"source_name\":\"amount\",\"name\":\"amount\",\"type\":\"long\"},"
                        // Physical and exposed names differ on purpose: a collision check that looked at only
                        // one of them would let an add take the other and split ClickHouse from the catalog.
                        + "{\"source_name\":\"employee_name_raw\",\"name\":\"employee_name\",\"type\":\"string\","
                        + "\"sensitive\":true}],\"ordering_key\":[\"k\"]}")
                .andExpect(status().isOk());
        grant(TABLE, OWNERS, "{\"selector\":\"all\"}", "get", "read", "modify").andExpect(status().isOk());
        grant(TABLE, ANALYSTS, "{\"selector\":\"non_sensitive\"}", "read").andExpect(status().isOk());
        grant(TABLE, STEWARDS, null, "modify").andExpect(status().isOk());
    }

    @AfterEach
    void dropTable() throws Exception {
        mockMvc.perform(delete(BASE + "/" + TABLE).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())));
    }

    @Test
    void theManagementSurfaceShowsEveryColumnToAnyCallerThatMayGetTheTable() throws Exception {
        for (final String role : List.of(OWNERS, STEWARDS)) {
            mockMvc.perform(get(BASE + "/" + TABLE).header(HttpHeaders.AUTHORIZATION, bearer(caller(role))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.columns.length()").value(3))
                    .andExpect(jsonPath("$.columns[?(@.name == 'employee_name')].sensitive").value(true))
                    .andExpect(jsonPath("$.permissions.sensitive").doesNotExist());
            mockMvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, bearer(caller(role))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.tables[?(@.name == '" + TABLE + "')].column_count").value(3));
        }
        // A reader that may not get the table does not reach the management surface at all.
        mockMvc.perform(get(BASE + "/" + TABLE).header(HttpHeaders.AUTHORIZATION, bearer(caller(ANALYSTS))))
                .andExpect(status().isNotFound());
        mockMvc.perform(get(BASE).header(HttpHeaders.AUTHORIZATION, bearer(caller(ANALYSTS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables[*].name", not(hasItem(TABLE))));
    }

    @Test
    void theQuerySurfaceFollowsEachReadersSelector() throws Exception {
        final String schema = "/v1/queries/entities/schema/" + TABLE;
        mockMvc.perform(get(schema).header(HttpHeaders.AUTHORIZATION, bearer(caller(OWNERS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[*].name", hasItem("employee_name")));
        mockMvc.perform(get(schema).header(HttpHeaders.AUTHORIZATION, bearer(caller(ANALYSTS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[*].name", hasItem("amount")))
                .andExpect(jsonPath("$.fields[*].name", not(hasItem("employee_name"))));
        // A steward holds modify, which implies get and not read: no query entity.
        mockMvc.perform(get(schema).header(HttpHeaders.AUTHORIZATION, bearer(caller(STEWARDS))))
                .andExpect(status().isNotFound());

        // non_sensitive is judged when the request is served: a declassified column is the analyst's at once.
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS), "{\"update\":[{\"name\":\"employee_name\",\"sensitive\":false}]}")
                .andExpect(status().isOk());
        mockMvc.perform(get(schema).header(HttpHeaders.AUTHORIZATION, bearer(caller(ANALYSTS))))
                .andExpect(jsonPath("$.fields[*].name", hasItem("employee_name")));
    }

    @Test
    void modifyHolderClassifiesInBothDirections() throws Exception {
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS),
                "{\"update\":[{\"name\":\"employee_name\",\"sensitive\":false},"
                        + "{\"name\":\"amount\",\"sensitive\":true}]}")
                .andExpect(status().isOk());
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS),
                "{\"add\":[{\"source_name\":\"salary\",\"name\":\"salary\",\"type\":\"long\",\"sensitive\":true}]}")
                .andExpect(status().isOk());

        mockMvc.perform(get(BASE + "/" + TABLE).header(HttpHeaders.AUTHORIZATION, bearer(caller(STEWARDS))))
                .andExpect(jsonPath("$.columns[?(@.name == 'employee_name')].sensitive").value(false))
                .andExpect(jsonPath("$.columns[?(@.name == 'amount')].sensitive").value(true))
                .andExpect(jsonPath("$.columns[?(@.name == 'salary')].sensitive").value(true));
    }

    @Test
    void collisionWithTheSensitiveExposedNameIsRefusedBeforeAnyAlter() throws Exception {
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS),
                "{\"add\":[{\"source_name\":\"e2\",\"name\":\"employee_name\",\"type\":\"string\"}]}")
                .andExpect(status().isUnprocessableContent());
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS),
                "{\"rename\":[{\"from\":\"amount\",\"to\":\"employee_name\"}]}")
                .andExpect(status().isUnprocessableContent());

        // Nothing reached ClickHouse: the table still takes a plain add, and `amount` is where it was.
        perform(patch(BASE + "/" + TABLE + "/schema"), caller(STEWARDS),
                "{\"add\":[{\"source_name\":\"e2\",\"name\":\"e2\",\"type\":\"string\"}]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns[*].name", hasItem("amount")));
    }

    @Test
    void definingSensitiveColumnNeedsOnlyModify() throws Exception {
        final String pending = "classification_pending";
        perform(post(BASE), fullAdmin(), "{\"name\":\"" + pending + "\",\"description\":\"p\",\"type\":\"source\"}")
                .andExpect(status().isCreated());
        try {
            grant(pending, STEWARDS, null, "modify").andExpect(status().isOk());
            final String schema = "{\"columns\":[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},"
                    + "{\"source_name\":\"ssn\",\"name\":\"ssn\",\"type\":\"string\",\"sensitive\":true}],"
                    + "\"ordering_key\":[\"k\"]}";
            perform(post(BASE + "/" + pending + "/schema"), caller(STEWARDS), schema)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.columns[?(@.name == 'ssn')].sensitive").value(true));
        } finally {
            mockMvc.perform(delete(BASE + "/" + pending).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())));
        }
    }

    @Test
    void draftSaveFollowsTheModifyGrantAndNeedsNoClearance() throws Exception {
        final String draft = "classification_draft";
        perform(post(BASE), fullAdmin(), "{\"name\":\"" + draft + "\",\"type\":\"source\"}").andExpect(status().isCreated());
        try {
            grant(draft, STEWARDS, null, "modify").andExpect(status().isOk());
            grant(draft, ANALYSTS, "{\"selector\":\"all\"}", "read").andExpect(status().isOk());
            final String plain = "{\"columns\":[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"}]}";
            final String sensitive = "{\"columns\":[{\"source_name\":\"k\",\"name\":\"k\",\"type\":\"string\"},"
                    + "{\"source_name\":\"ssn\",\"name\":\"ssn\",\"type\":\"string\",\"sensitive\":true}]}";
            final String path = BASE + "/" + draft + "/schema";

            // Reading every column is no schema authority.
            perform(put(path), caller(ANALYSTS), plain)
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("forbidden"));
            // modify alone declares a sensitive column, and the steward sees it on the management surface.
            perform(put(path), caller(STEWARDS), sensitive).andExpect(status().isOk())
                    .andExpect(jsonPath("$.columns.length()").value(2))
                    .andExpect(jsonPath("$.columns[?(@.name == 'ssn')].sensitive").value(true));
            mockMvc.perform(get(BASE + "/" + draft).header(HttpHeaders.AUTHORIZATION, bearer(caller(STEWARDS))))
                    .andExpect(jsonPath("$.columns.length()").value(2));

            // A save that omits it drops it like any other column.
            perform(put(path), caller(STEWARDS), plain).andExpect(status().isOk());
            mockMvc.perform(get(BASE + "/" + draft).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                    .andExpect(jsonPath("$.columns.length()").value(1));
        } finally {
            mockMvc.perform(delete(BASE + "/" + draft).header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())));
        }
    }

    @Test
    void theGrantPrivilegeAloneDoesNotChangeTheFlag() throws Exception {
        final String granter = JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", "granter-user", "roles", List.of("granter"), "email", "granter@test"));
        perform(patch(BASE + "/" + TABLE + "/schema"), granter,
                "{\"update\":[{\"name\":\"amount\",\"sensitive\":true}]}")
                .andExpect(status().isForbidden());
    }

    @Test
    void revisionReadListsEveryColumn() throws Exception {
        // The latest revision of the table is the grant edit in setUp, authorized against the table's live entries.
        final String feed = mockMvc.perform(post("/v1/activities")
                        .header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filters\":[{\"column\":\"resourceId\",\"operator\":\"eq\","
                                + "\"value\":\"" + TABLE + "\"}],"
                                + "\"sorts\":[{\"column\":\"epochTimestampMs\",\"direction\":\"DESC\"}]}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        final int revision = Integer.parseInt(com.jayway.jsonpath.JsonPath.read(feed, "$.data[0].revision").toString());

        mockMvc.perform(get(BASE + "/" + TABLE + "/revision/" + revision).header(HttpHeaders.AUTHORIZATION, bearer(caller(STEWARDS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns[*].name", hasItem("employee_name")));
    }

    @Test
    void theRetiredGrantKeysAndReadWithoutColumnsAreRefused() throws Exception {
        for (final String retired : List.of("read_sensitive", "sensitive", "list")) {
            grant(TABLE, OWNERS, "{\"selector\":\"all\"}", retired)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error").value("validation_error"));
        }
        grant(TABLE, OWNERS, null, "read")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("validation_error"));
        grant(TABLE, OWNERS, "{\"selector\":\"everything\"}", "read")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error").value("validation_error"));
    }

    // --- helpers --------------------------------------------------------------------------------------

    /** Replaces {@code role}'s entry on {@code table}, at the table's current generation; {@code columns} is raw JSON or null. */
    private ResultActions grant(String table, String role, String columns, String... privileges) throws Exception {
        final String access = mockMvc.perform(get(BASE + "/" + table + "/access").header(HttpHeaders.AUTHORIZATION, bearer(fullAdmin())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return perform(put(BASE + "/" + table + "/access?role=" + role), fullAdmin(),
                "{\"generation\":" + com.jayway.jsonpath.JsonPath.read(access, "$.generation")
                        + ",\"privileges\":[\"" + String.join("\",\"", privileges) + "\"]"
                        + (columns == null ? "" : ",\"columns\":" + columns) + "}");
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, String token, String body) throws Exception {
        return mockMvc.perform(request
                .header(HttpHeaders.AUTHORIZATION, bearer(token))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private static String fullAdmin() {
        return JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", "full-user", "roles", List.of("admin"), "email", "full@test"));
    }

    /** A caller whose only role is {@code role}, unmapped on the readonly issuer: entries alone decide. */
    private static String caller(String role) {
        return JwtTestTokens.token(READONLY_ISSUER, AUDIENCE,
                Map.of("sub", role + "-user", "roles", List.of(role), "email", role + "@test"));
    }
}
