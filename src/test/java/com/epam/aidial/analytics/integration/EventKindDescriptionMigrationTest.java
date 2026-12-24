package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V64__event_kind_description.sql} against the seeded {@code event_kind} description and against one an
 * operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class EventKindDescriptionMigrationTest {

    private static final String BEFORE = "63";
    private static final String UNDER_TEST = "64";
    private static final String COLUMN = "event_kind";

    @Test
    void seededDescriptionIsCorrected() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("event_kind_description_seeded")) {
            database.migrateTo(BEFORE);
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN))
                    .contains("llm_call (chat completions", "embedding", "mcp", "route", "count_tokens (an Anthropic",
                            "rate (a rating)", "Anthropic Messages", "OpenAI Responses", "until they are re-ingested");
        }
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("event_kind_description_edited")) {
            database.migrateTo(BEFORE);
            database.editDescription(COLUMN, "Our own words.");
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN)).isEqualTo("Our own words.");
        }
    }
}
