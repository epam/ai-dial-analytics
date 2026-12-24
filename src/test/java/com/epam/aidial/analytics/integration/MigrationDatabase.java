package com.epam.aidial.analytics.integration;

import org.flywaydb.core.Flyway;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A throwaway database on the shared PostgreSQL container, for a test that migrates to one version, changes a {@code dial_usage_log}
 * column description and migrates on, which a Spring-context test cannot do. Closing it drops the database.
 */
final class MigrationDatabase implements AutoCloseable {

    private static final String LOCATION = "classpath:db/migration/postgres";

    private final String name;

    private MigrationDatabase(String name) {
        this.name = name;
    }

    static MigrationDatabase create(String name) throws SQLException {
        MigrationDatabase database = new MigrationDatabase(name);
        database.close();
        executeAsAdmin("CREATE DATABASE " + name);
        return database;
    }

    void migrateTo(String version) {
        Flyway.configure()
                .dataSource(PostgresContainerSupport.jdbcUrlFor(name), PostgresContainerSupport.username(), PostgresContainerSupport.password())
                .locations(LOCATION)
                .target(version)
                .load()
                .migrate();
    }

    String description(String column) throws SQLException {
        try (Connection connection = connect(PostgresContainerSupport.jdbcUrlFor(name));
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT description FROM column_mapping WHERE table_name = 'dial_usage_log' AND source_name = ?")) {
            statement.setString(1, column);
            try (ResultSet rs = statement.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        }
    }

    void editDescription(String column, String description) throws SQLException {
        try (Connection connection = connect(PostgresContainerSupport.jdbcUrlFor(name));
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE column_mapping SET description = ? WHERE table_name = 'dial_usage_log' AND source_name = ?")) {
            statement.setString(1, description);
            statement.setString(2, column);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    @Override
    public void close() throws SQLException {
        executeAsAdmin("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
    }

    private static void executeAsAdmin(String sql) throws SQLException {
        try (Connection connection = connect(PostgresContainerSupport.jdbcUrl()); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, PostgresContainerSupport.username(), PostgresContainerSupport.password());
    }
}
