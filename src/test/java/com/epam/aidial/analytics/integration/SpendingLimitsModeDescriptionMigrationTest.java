package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V67__spending_limits_mode_description.sql} against the seeded {@code spending_limits_mode} description and against one an
 * operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class SpendingLimitsModeDescriptionMigrationTest {

    private static final String BEFORE = "66";
    private static final String UNDER_TEST = "67";
    private static final String COLUMN = "spending_limits_mode";

    @Test
    void seededDescriptionIsCorrected() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("spending_limits_mode_description_seeded")) {
            database.migrateTo(BEFORE);
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN))
                    .contains("an API key caller's while the mode is shadow or enforce", "checks token callers only",
                            "until they are re-ingested")
                    .doesNotContain("NULL for an API key caller");
        }
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("spending_limits_mode_description_edited")) {
            database.migrateTo(BEFORE);
            database.editDescription(COLUMN, "Our own words.");
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN)).isEqualTo("Our own words.");
        }
    }
}
