package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V71__budget_package_column_and_outcome_description.sql} against the {@code budget_outcome} description V62
 * wrote and against one an operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class BudgetOutcomeDescriptionMigrationTest {

    private static final String BEFORE = "70";
    private static final String UNDER_TEST = "71";
    private static final String COLUMN = "budget_outcome";

    @Test
    void seededDescriptionIsCorrected() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("budget_outcome_description_seeded")) {
            database.migrateTo(BEFORE);
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN))
                    .contains("exhausted (the budget that would pay, or a spending cap, was used up)",
                            "not attached to a budget is reported in enforce mode only",
                            "none covers the caller and the model, the one named or set as default does not apply, or none was named",
                            "in enforce mode when the producer writes a row", "until they are re-ingested")
                    .doesNotContain("every such budget was used up");
        }
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        try (MigrationDatabase database = MigrationDatabase.create("budget_outcome_description_edited")) {
            database.migrateTo(BEFORE);
            database.editDescription(COLUMN, "Our own words.");
            database.migrateTo(UNDER_TEST);

            assertThat(database.description(COLUMN)).isEqualTo("Our own words.");
        }
    }
}
