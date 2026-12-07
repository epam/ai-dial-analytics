package com.epam.aidial.analytics.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V64__event_kind_description.sql} against the seeded {@code event_kind} description and against one an
 * operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class EventKindDescriptionMigrationTest {

    private static final String LOCATION = "classpath:db/migration/postgres";
    private static final String BEFORE = "63";
    private static final String UNDER_TEST = "64";
    private static final String SEEDED = "event_kind_description_seeded";
    private static final String EDITED = "event_kind_description_edited";

    @AfterAll
    static void dropDatabases() throws SQLException {
        dropDatabase(SEEDED);
        dropDatabase(EDITED);
    }

    @Test
    void seededDescriptionIsCorrected() throws SQLException {
        final String database = SEEDED;
        recreateDatabase(database);
        flyway(database, BEFORE).migrate();
        flyway(database, UNDER_TEST).migrate();

        assertThat(description(database))
                .contains("llm_call (chat completions", "embedding", "mcp", "route", "count_tokens (an Anthropic",
                        "rate (a rating)", "Anthropic Messages", "OpenAI Responses", "until they are re-ingested");
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        final String database = EDITED;
        recreateDatabase(database);
        flyway(database, BEFORE).migrate();
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE column_mapping SET description = 'Our own words.'"
                    + " WHERE table_name = 'dial_usage_log' AND source_name = 'event_kind'");
        }
        flyway(database, UNDER_TEST).migrate();

        assertThat(description(database)).isEqualTo("Our own words.");
    }

    private static String description(String database) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT description FROM column_mapping"
                        + " WHERE table_name = 'dial_usage_log' AND source_name = 'event_kind'")) {
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        }
    }

    private static void recreateDatabase(String database) throws SQLException {
        try (Connection admin = admin(); Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
            statement.execute("CREATE DATABASE " + database);
        }
    }

    private static void dropDatabase(String database) throws SQLException {
        try (Connection admin = admin(); Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    private static Connection admin() throws SQLException {
        return DriverManager.getConnection(PostgresContainerSupport.jdbcUrl(), PostgresContainerSupport.username(),
                PostgresContainerSupport.password());
    }

    private static Flyway flyway(String database, String target) {
        return Flyway.configure()
                .dataSource(PostgresContainerSupport.jdbcUrlFor(database), PostgresContainerSupport.username(),
                        PostgresContainerSupport.password())
                .locations(LOCATION)
                .target(target)
                .load();
    }

    private static Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(PostgresContainerSupport.jdbcUrlFor(database),
                PostgresContainerSupport.username(), PostgresContainerSupport.password());
    }
}
