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
 * {@code dial_usage_log.budget_package} in {@code oidc} mode: a caller reading through the {@code non_sensitive} selector
 * sees it and can split spend by it, while the sensitive {@code budget_policy} beside it stays an unknown field.
 */
class BudgetPackageColumnAuthIntegrationTest extends AbstractOidcAuthIntegrationTest {

    private static String readOnlyToken() {
        return JwtTestTokens.token(READONLY_ISSUER, AUDIENCE,
                Map.of("sub", "readonly-user", "roles", List.of("viewer"), "email", "readonly@test"));
    }

    @Test
    void readOnlyCallerSeesThePackageButNotThePolicy() throws Exception {
        mockMvc.perform(get("/v1/queries/entities/schema/dial_usage_log")
                        .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fields[?(@.name=='budget_package')].tag", contains("cost")))
                .andExpect(jsonPath("$.fields[?(@.name=='budget_policy')]", empty()));
    }

    @Test
    void readOnlyCallerGroupsSpendByPackageButNotByPolicy() throws Exception {
        mockMvc.perform(post("/v1/queries/execute-sql").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken()))
                        .content(spendBy("budget_package")))
                .andExpect(status().isOk());
        mockMvc.perform(post("/v1/queries/execute-sql").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, bearer(readOnlyToken()))
                        .content(spendBy("budget_policy")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("bad_request"));
    }

    private static String spendBy(String column) {
        return "{\"sql\":\"SELECT " + column + ", sum(deployment_price) AS spend FROM dial_usage_log GROUP BY " + column + " LIMIT 10\"}";
    }
}
