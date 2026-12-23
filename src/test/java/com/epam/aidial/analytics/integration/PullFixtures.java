package com.epam.aidial.analytics.integration;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A {@code history} target with its pull pipeline, as JSON, for the pull integration tests. */
final class PullFixtures {

    static final String SETTING = "/v1/settings/pull-sources";
    static final String ALLOW = "{\"sources\":[{\"connection\":\"dial-core\",\"path\":\"v1/admin/spending-limits\"}]}";
    static final String ALLOW_NONE = "{\"sources\":[]}";

    static final String TRIGGER = "\"trigger\":{\"kind\":\"schedule\",\"cron\":\"0 */5 * * * *\"}";
    static final String SOURCE = "\"source\":{\"connection\":\"dial-core\",\"path\":\"v1/admin/spending-limits\","
            + "\"records\":\"budgets\",\"expect\":{\"formatVersion\":1},"
            + "\"as_of\":{\"field\":\"configBuiltAt\",\"max_age\":\"3m\"}}";
    static final String COLUMNS = "\"columns\":[{\"column\":\"id\",\"source\":\"id\"},"
            + "{\"column\":\"origin\",\"source\":\"origin\"},{\"column\":\"limit_month\",\"source\":\"limits.month\"}]";
    static final String WRITE = "\"write\":{\"mode\":\"history\",\"key\":[\"id\",\"origin\"],\"changed_at\":\"updatedAt\"}";
    static final String DECLARATION = String.join(",", TRIGGER, SOURCE, COLUMNS, WRITE);

    private PullFixtures() {
    }

    static String column(String name, String type, boolean nullable) {
        return "{\"source_name\":\"" + name + "\",\"name\":\"" + name + "\",\"type\":\"" + type + "\",\"nullable\":" + nullable + "}";
    }

    static String columns(String... columns) {
        return Stream.of(columns).collect(Collectors.joining(",", "[", "]"));
    }

    static void historyTable(MockMvc mvc, String name, String... extraColumns) throws Exception {
        final String[] columns = Stream.concat(Stream.of(column("id", "string", false), column("origin", "string", false),
                column("limit_month", "decimal", true), column("valid_from", "timestamp", false),
                column("valid_to", "timestamp", true), column("valid_from_source", "string", false)),
                Stream.of(extraColumns)).toArray(String[]::new);
        IntegrationTables.upsertSource(mvc, name, columns(columns), "[\"id\",\"origin\",\"valid_from\"]");
    }

    static String pipeline(String name, String target, String declaration) {
        return "{\"name\":\"" + name + "\",\"kind\":\"pull\",\"target\":\"" + target + "\"," + declaration + "}";
    }

    static void allow(MockMvc mvc) throws Exception {
        mvc.perform(put(SETTING).contentType(MediaType.APPLICATION_JSON).content(ALLOW)).andExpect(status().isOk());
    }

    static void register(MockMvc mvc, String name, String target, String declaration) throws Exception {
        mvc.perform(post("/v1/pipelines").contentType(MediaType.APPLICATION_JSON).content(pipeline(name, target, declaration)))
                .andExpect(status().isCreated());
    }

    static void enable(MockMvc mvc, String name) throws Exception {
        mvc.perform(patch("/v1/pipelines/" + name).contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
                .andExpect(status().isOk());
    }
}
