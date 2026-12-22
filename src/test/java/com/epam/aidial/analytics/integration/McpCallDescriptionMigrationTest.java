package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V66__mcp_call_descriptions.sql} against the seeded {@code mcp_method} and {@code mcp_tool_call_name}
 * descriptions and against one an operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class McpCallDescriptionMigrationTest {

    private static final String BEFORE = "65";
    private static final String UNDER_TEST = "66";
    private static final String METHOD = "mcp_method";
    private static final String TOOL = "mcp_tool_call_name";

    @Test
    void seededDescriptionsAreReplaced() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("mcp_call_description_seeded")) {
            database.migrateTo(BEFORE);
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(METHOD)).contains("tools/list", "event_kind = 'mcp'", "until they are re-ingested");
            assertThat(database.description(TOOL)).contains("tools/call", "256 characters", "prompts/get", "until they are re-ingested");
        }
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("mcp_call_description_edited")) {
            database.migrateTo(BEFORE);
            database.editDescription(TOOL, "Our own words.");
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(TOOL)).isEqualTo("Our own words.");
            assertThat(database.description(METHOD)).contains("event_kind = 'mcp'");
        }
    }
}
