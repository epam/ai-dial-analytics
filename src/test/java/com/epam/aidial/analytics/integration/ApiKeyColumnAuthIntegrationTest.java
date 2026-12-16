package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.web.security.JwtTestTokens;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The seeded sensitivity of {@code dial_usage_log}'s API key columns in {@code oidc} mode: a caller whose read-column
 * policy is {@code non_sensitive} (the read-only admin bundle) neither sees them in the query schema nor can name them
 * in a query, while the router pick and the cache TTL split stay visible to it; an {@code all} reader sees them.
 */
class ApiKeyColumnAuthIntegrationTest extends AbstractOidcAuthIntegrationTest {

    private static final List<String> KEY_COLUMNS = List.of("api_key_id", "api_key_uid");

    private static String fullAdminToken() {
        return JwtTestTokens.token(FULL_ISSUER, AUDIENCE,
                Map.of("sub", "full-user", "roles", List.of("admin"), "email", "full@test"));
    }

    private static String readOnlyToken() {
        return JwtTestTokens.token(READONLY_ISSUER, AUDIENCE,
                Map.of("sub", "readonly-user", "roles", List.of("viewer"), "email", "readonly@test"));
    }

    @Test
    void readOnlyCallerSeesNeitherKeyColumnButTheRouterPickAndTtlSplit() throws Exception {
        for (String column : KEY_COLUMNS) {
            mockMvc.perform(get("/v1/queries/entities/schema/dial_usage_log")
                            .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.fields[?(@.name=='" + column + "')]", empty()))
                    .andExpect(jsonPath("$.fields[?(@.name=='selection_router')].name", contains("selection_router")))
                    .andExpect(jsonPath("$.fields[?(@.name=='cache_creation_tokens_by_ttl')].name",
                            contains("cache_creation_tokens_by_ttl")));
            mockMvc.perform(get("/v1/queries/entities/schema/dial_usage_log")
                            .header(HttpHeaders.AUTHORIZATION, bearer(fullAdminToken())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.fields[?(@.name=='" + column + "')].name", contains(column)));
        }
    }

    @Test
    void keyColumnIsUnknownFieldForReadOnlyCaller() throws Exception {
        for (String column : KEY_COLUMNS) {
            mockMvc.perform(post("/v1/queries/execute").contentType(MediaType.APPLICATION_JSON)
                            .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken()))
                            .content("{\"entity\":\"dial_usage_log\",\"mode\":\"row\",\"select\":["
                                    + "{\"expr\":{\"type\":\"field\",\"name\":\"user_hash\"}},"
                                    + "{\"expr\":{\"type\":\"field\",\"name\":\"" + column + "\"}}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"));
            mockMvc.perform(post("/v1/queries/execute-sql").contentType(MediaType.APPLICATION_JSON)
                            .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken()))
                            .content("{\"sql\":\"SELECT user_hash, " + column + " FROM dial_usage_log LIMIT 1\"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("bad_request"));
        }
    }
}
