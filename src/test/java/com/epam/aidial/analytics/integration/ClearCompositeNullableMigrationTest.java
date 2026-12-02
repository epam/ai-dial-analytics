package com.epam.aidial.analytics.integration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V63__clear_nullable_on_composite_columns.sql} against column rows as an earlier build could leave them:
 * an {@code object} column claiming {@code nullable = true}, which no write path stores today, so a Spring-context test
 * cannot produce it.
 */
class ClearCompositeNullableMigrationTest {

    private static final String DATABASE = "clear_composite_nullable_probe";
    private static final String LOCATION = "classpath:db/migration/postgres";
    private static final String BEFORE = "62";
    private static final String UNDER_TEST = "63";

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        recreateDatabase();
        flyway(BEFORE).migrate();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("INSERT INTO table_definition (name, type, status) VALUES ('cn_source', 'SOURCE', 'ACTIVE')");
            statement.execute("INSERT INTO table_definition (name, type, status, source_table, grain_key)"
                    + " VALUES ('cn_labels', 'ENRICHMENT', 'ACTIVE', 'cn_source', 'id')");
            column(statement, "cn_source", "id", "string", null, false, "id column", 0);
            column(statement, "cn_source", "doc", "object", null, true, "a document", 1);
            column(statement, "cn_source", "tags", "array", "string", true, null, 2);
            column(statement, "cn_source", "attrs", "map", null, true, null, 3);
            column(statement, "cn_source", "note", "string", null, true, "kept nullable", 4);
            column(statement, "cn_source", "plain", "object", null, false, null, 5);
            column(statement, "cn_labels", "verdict", "object", null, true, "label", 0);
            column(statement, "cn_labels", "score", "long", null, true, null, 1);
        }
        flyway(UNDER_TEST).migrate();
    }

    @AfterAll
    static void dropProbeDatabase() throws SQLException {
        try (Connection admin = DriverManager.getConnection(PostgresContainerSupport.jdbcUrl(),
                        PostgresContainerSupport.username(), PostgresContainerSupport.password());
                Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
        }
    }

    @Test
    void compositeColumnsLoseNullableOnEveryKind() throws SQLException {
        assertThat(nullable()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "cn_source.id", false,
                "cn_source.doc", false,
                "cn_source.tags", false,
                "cn_source.attrs", false,
                "cn_source.note", true,
                "cn_source.plain", false,
                "cn_labels.verdict", false,
                "cn_labels.score", true));
    }

    @Test
    void everyOtherAttributeIsUntouched() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT name || '/' || type || '/' || coalesce(element_type, '-')"
                        + " || '/' || coalesce(description, '-') || '/' || ordinal FROM column_mapping"
                        + " WHERE table_name = 'cn_source' AND source_name = 'tags'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("tags/array/string/-/2");
        }
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT description FROM column_mapping"
                        + " WHERE table_name = 'cn_labels' AND source_name = 'verdict'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("label");
        }
    }

    private static Map<String, Boolean> nullable() throws SQLException {
        final Map<String, Boolean> rows = new LinkedHashMap<>();
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT table_name || '.' || source_name, nullable FROM column_mapping"
                        + " WHERE table_name IN ('cn_source', 'cn_labels')")) {
            while (rs.next()) {
                rows.put(rs.getString(1), rs.getBoolean(2));
            }
        }
        return rows;
    }

    private static void column(Statement statement, String table, String name, String type, String elementType,
            boolean nullable, String description, int ordinal) throws SQLException {
        statement.execute("INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable,"
                + " description, ordinal) VALUES ('" + table + "', '" + name + "', '" + name + "', '" + type + "', "
                + (elementType == null ? "NULL" : "'" + elementType + "'") + ", " + nullable + ", "
                + (description == null ? "NULL" : "'" + description + "'") + ", " + ordinal + ")");
    }

    private static void recreateDatabase() throws SQLException {
        try (Connection admin = DriverManager.getConnection(PostgresContainerSupport.jdbcUrl(),
                        PostgresContainerSupport.username(), PostgresContainerSupport.password());
                Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + DATABASE + " WITH (FORCE)");
            statement.execute("CREATE DATABASE " + DATABASE);
        }
    }

    private static Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(PostgresContainerSupport.jdbcUrlFor(DATABASE), PostgresContainerSupport.username(),
                        PostgresContainerSupport.password())
                .locations(LOCATION)
                .target(target)
                .load();
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(PostgresContainerSupport.jdbcUrlFor(DATABASE),
                PostgresContainerSupport.username(), PostgresContainerSupport.password());
    }
}
