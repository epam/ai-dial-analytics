package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.epam.aidial.analytics.integration.RunnerCalls.runnerPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Follows the example of {@code docs/pull-pipelines.md} with the guide's own request bodies. */
class PullPipelinesGuideIntegrationTest extends AbstractClickHouseIntegrationTest {

    private static final Path GUIDE = Path.of("docs/pull-pipelines.md");
    private static final String TARGET = "/v1/tables/price_versions";
    private static final String PIPELINE = "/v1/pipelines/price-versions-pull";

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void tearDown() throws Exception {
        mockMvc.perform(delete(PIPELINE));
        mockMvc.perform(delete(TARGET));
        jdbc.update("DELETE FROM instance_setting");
    }

    @Test
    void exampleRegistersPassesItsDryRunAndEnables() throws Exception {
        call(put(PullFixtures.SETTING), block("pull-sources")).andExpect(status().isOk());
        call(post("/v1/tables"), block("table")).andExpect(status().isCreated());
        call(post(TARGET + "/schema"), block("schema")).andExpect(status().isOk());
        call(post("/v1/pipelines"), block("pipeline")).andExpect(status().isCreated());

        final String document = block("document").replace("2026-12-23T10:00:00Z", Instant.now().toString());
        call(runnerPost(PIPELINE + "/snapshot/preview"), "{\"generation\":1,\"document\":" + document + "}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("pending"))
                .andExpect(jsonPath("$.counts.added").value(2))
                .andExpect(jsonPath("$.changes[*].op", contains("add", "add")));
        call(patch(PIPELINE), "{\"enabled\":true}").andExpect(status().isOk());
    }

    private ResultActions call(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String block(String name) throws Exception {
        final Matcher block = Pattern.compile("```json " + name + "\\n(.*?)```", Pattern.DOTALL).matcher(Files.readString(GUIDE));
        assertThat(block.find()).as("the guide's `%s` block", name).isTrue();
        return block.group(1).replaceAll("(?m)^ *# optional\\n", "");
    }
}
