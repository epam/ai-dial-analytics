package com.epam.aidial.analytics.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V66__mcp_call_descriptions.sql} against the seeded {@code mcp_method} and {@code mcp_tool_call_name}
 * descriptions and against one an operator edited, which a Spring-context test cannot set up before the migration runs.
 */
class McpCallDescriptionMigrationTest {

    private static final String LOCATION = "classpath:db/migration/postgres";
    private static final String BEFORE = "65";
    private static final String UNDER_TEST = "66";
    private static final String SEEDED = "mcp_call_description_seeded";
    private static final String EDITED = "mcp_call_description_edited";
    private static final String METHOD = "mcp_method";
    private static final String TOOL = "mcp_tool_call_name";

    @AfterAll
    static void dropDatabases() throws SQLException {
        dropDatabase(SEEDED);
        dropDatabase(EDITED);
    }

    @Test
    void seededDescriptionsAreReplaced() throws SQLException {
        final String database = SEEDED;
        recreateDatabase(database);
        flyway(database, BEFORE).migrate();
        flyway(database, UNDER_TEST).migrate();

        assertThat(description(database, METHOD)).contains("tools/list", "event_kind = 'mcp'", "until they are re-ingested");
        assertThat(description(database, TOOL)).contains("tools/call", "256 characters", "prompts/get", "until they are re-ingested");
    }

    @Test
    void editedDescriptionIsKept() throws SQLException {
        final String database = EDITED;
        recreateDatabase(database);
        flyway(database, BEFORE).migrate();
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute("UPDATE column_mapping SET description = 'Our own words.'"
                    + " WHERE table_name = 'dial_usage_log' AND source_name = '" + TOOL + "'");
        }
        flyway(database, UNDER_TEST).migrate();

        assertThat(description(database, TOOL)).isEqualTo("Our own words.");
        assertThat(description(database, METHOD)).contains("event_kind = 'mcp'");
    }

    private static String description(String database, String column) throws SQLException {
        try (Connection connection = connect(database);
                PreparedStatement statement = connection.prepareStatement("SELECT description FROM column_mapping"
                        + " WHERE table_name = 'dial_usage_log' AND source_name = ?")) {
            statement.setString(1, column);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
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
