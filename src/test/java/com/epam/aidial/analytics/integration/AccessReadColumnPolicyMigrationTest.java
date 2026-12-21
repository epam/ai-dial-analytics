package com.epam.aidial.analytics.integration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives {@code V71__access_read_column_policies.sql} against catalog rows as {@code V70} leaves them, by the rule of
 * "Read policy transition never silently widens legacy access": the retired {@code sensitive} key becomes {@code all} or
 * keeps its list, an uncleared read becomes {@code non_sensitive}, an uncleared list loses its sensitive names, the
 * generation and the marks of rewritten roles move by one, and a revision keeps its entries as recorded. A second
 * database holds an entry whose list would end empty: the migration fails naming the table and the role and converts
 * nothing.
 */
class AccessReadColumnPolicyMigrationTest {

    private static final String DATABASE = "access_read_policy_probe";
    private static final String FAILING = "access_read_policy_fail_probe";
    private static final String LOCATION = "classpath:db/migration/postgres";
    private static final String CLEARED_ACCESS = "{\"get\": [\"G\"], \"read\": [\"X\", \"R\"], \"sensitive\": [\"X\", \"Y\", \"P\"]}";

    private static String failure;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        recreate(DATABASE);
        flyway(DATABASE, "70").migrate();
        execute(DATABASE, "INSERT INTO table_definition (name, type, status, access, column_policies, access_generation) VALUES"
                + " ('mc_cleared', 'SOURCE', 'ACTIVE', '" + CLEARED_ACCESS + "'::jsonb, '{\"Y\": [\"a\", \"s\"]}'::jsonb, 4),"
                + " ('mc_lists', 'SOURCE', 'ACTIVE', '{\"read\": [\"L\"]}'::jsonb,"
                + "   '{\"L\": [\"s\", \"a\", \"mc_lists_e.note\", \"mc_lists_e.label\"], \"N\": [\"a\"]}'::jsonb, 7),"
                + " ('mc_untouched', 'SOURCE', 'ACTIVE', '{\"get\": [\"G\"], \"write\": [\"W\"]}'::jsonb, '{\"C\": [\"a\"]}'::jsonb, 3),"
                + " ('mc_empty_key', 'SOURCE', 'ACTIVE', '{\"sensitive\": [], \"get\": [\"G\"]}'::jsonb, '{}'::jsonb, 2)");
        execute(DATABASE, "INSERT INTO table_definition (name, type, status, source_table, access) VALUES"
                + " ('mc_lists_e', 'ENRICHMENT', 'ACTIVE', 'mc_lists', '{}'::jsonb)");
        execute(DATABASE, "INSERT INTO table_definition (name, type, status, access, column_policies) VALUES"
                + " ('mc_edge', 'SOURCE', 'ACTIVE', '{\"read\": [\"*\", \"Q\"], \"sensitive\": [\"Z\"]}'::jsonb,"
                + "   '{\"Q\": null, \"Z\": null}'::jsonb)");
        execute(DATABASE, "INSERT INTO table_definition (name, type, status, source_table, access) VALUES"
                + " ('mc_edge_e', 'ENRICHMENT', 'ACTIVE', 'mc_edge', '{\"read\": [\"E\"], \"sensitive\": [\"F\"]}'::jsonb)");
        execute(DATABASE, "INSERT INTO column_mapping (table_name, source_name, name, type, sensitive, ordinal) VALUES"
                + " ('mc_cleared', 'a', 'a', 'string', FALSE, 0), ('mc_cleared', 's', 's', 'string', TRUE, 1),"
                + " ('mc_lists', 'a', 'a', 'string', FALSE, 0), ('mc_lists', 's_raw', 's', 'string', TRUE, 1),"
                + " ('mc_lists_e', 'note', 'note', 'string', TRUE, 0), ('mc_lists_e', 'label', 'label', 'string', FALSE, 1),"
                + " ('mc_untouched', 'a', 'a', 'string', FALSE, 0), ('mc_untouched', 's', 's', 'string', TRUE, 1)");
        execute(DATABASE, "INSERT INTO revinfo (id, timestamp) VALUES (1, 0)");
        execute(DATABASE, "INSERT INTO table_definition_aud (name, rev, revtype, access, row_policies, column_policies) VALUES"
                + " ('mc_cleared', 1, 0, '" + CLEARED_ACCESS + "'::jsonb, '{}'::jsonb, '{\"Y\": [\"a\", \"s\"]}'::jsonb)");
        execute(DATABASE, "UPDATE table_definition SET access = '{\"read\": [\"U\"]}'::jsonb,"
                + " column_policies = '{\"U\": [\"budget_cost_object\", \"cost_object_source\"]}'::jsonb WHERE name = 'dial_usage_log'");
        flyway(DATABASE, "71").migrate();

        recreate(FAILING);
        flyway(FAILING, "70").migrate();
        execute(FAILING, "INSERT INTO table_definition (name, type, status, access, column_policies, access_generation) VALUES"
                + " ('mf_first', 'SOURCE', 'ACTIVE', '{\"read\": [\"R\"], \"sensitive\": [\"S\"]}'::jsonb, '{}'::jsonb, 1),"
                + " ('mf_only_sensitive', 'SOURCE', 'ACTIVE', '{\"read\": [\"X\"]}'::jsonb, '{\"X\": [\"s\"]}'::jsonb, 1)");
        execute(FAILING, "INSERT INTO column_mapping (table_name, source_name, name, type, sensitive, ordinal) VALUES"
                + " ('mf_only_sensitive', 's', 's', 'string', TRUE, 0)");
        try {
            flyway(FAILING, "71").migrate();
        } catch (FlywayException ex) {
            failure = String.valueOf(ex.getMessage());
        }
    }

    @AfterAll
    static void dropProbeDatabases() throws SQLException {
        drop(DATABASE);
        drop(FAILING);
    }

    @Test
    void theRetiredKeyBecomesAllOrKeepsItsListAndAnUnclearedReadBecomesNonSensitive() throws SQLException {
        assertThat(scalar(DATABASE, "SELECT column_policies FROM table_definition WHERE name = 'mc_cleared'"))
                .isEqualTo(json("{\"P\": {\"selector\": \"all\"}, \"R\": {\"selector\": \"non_sensitive\"},"
                        + " \"X\": {\"selector\": \"all\"}, \"Y\": [\"a\", \"s\"]}"));
        assertThat(scalar(DATABASE, "SELECT access FROM table_definition WHERE name = 'mc_cleared'"))
                .as("the key is gone and every list is otherwise as stored").isEqualTo(json("{\"get\": [\"G\"], \"read\": [\"X\", \"R\"]}"));
    }

    @Test
    void anUnclearedListLosesItsSensitiveNamesEnrichmentColumnsIncluded() throws SQLException {
        assertThat(scalar(DATABASE, "SELECT column_policies FROM table_definition WHERE name = 'mc_lists'"))
                .isEqualTo(json("{\"L\": [\"a\", \"mc_lists_e.label\"], \"N\": [\"a\"]}"));
        assertThat(scalar(DATABASE, "SELECT column_policies FROM table_definition WHERE name = 'dial_usage_log'"))
                .as("the conversion reads the classification V69 left, which marks budget_cost_object sensitive")
                .isEqualTo(json("{\"U\": [\"cost_object_source\"]}"));
    }

    @Test
    void everyoneNullPoliciesAndEnrichmentRowsConvertByTheSameRule() throws SQLException {
        assertThat(scalar(DATABASE, "SELECT column_policies FROM table_definition WHERE name = 'mc_edge'"))
                .as("* converts like any role, a cleared role with no read gets all, and a JSON null is no policy")
                .isEqualTo(json("{\"*\": {\"selector\": \"non_sensitive\"}, \"Q\": {\"selector\": \"non_sensitive\"},"
                        + " \"Z\": {\"selector\": \"all\"}}"));
        assertThat(scalar(DATABASE, "SELECT access::text || ' ' || column_policies::text FROM table_definition WHERE name = 'mc_edge_e'"))
                .as("keys stored on an enrichment row follow the same rule")
                .isEqualTo(json("{\"read\": [\"E\"]}") + " " + json("{\"E\": {\"selector\": \"non_sensitive\"}, \"F\": {\"selector\": \"all\"}}"));
    }

    @Test
    void theGenerationAndTheMarksOfRewrittenRolesMoveByOne() throws SQLException {
        assertThat(scalar(DATABASE, "SELECT access_generation || ' ' || access_role_generations::text FROM table_definition WHERE name = 'mc_cleared'"))
                .isEqualTo("5 " + json("{\"P\": 5, \"R\": 5, \"X\": 5, \"Y\": 5}"));
        assertThat(scalar(DATABASE, "SELECT access_generation || ' ' || access_role_generations::text FROM table_definition WHERE name = 'mc_lists'"))
                .isEqualTo("8 " + json("{\"L\": 8}"));
        assertThat(scalar(DATABASE, "SELECT access_generation || ' ' || access_role_generations::text || ' ' || column_policies::text"
                + " FROM table_definition WHERE name = 'mc_untouched'"))
                .as("an entry without read or the key, whose list names no sensitive column")
                .isEqualTo("3 {} " + json("{\"C\": [\"a\"]}"));
        assertThat(scalar(DATABASE, "SELECT access_generation || ' ' || access::text FROM table_definition WHERE name = 'mc_empty_key'"))
                .as("an empty retired list rewrites no entry").isEqualTo("2 " + json("{\"get\": [\"G\"]}"));
    }

    @Test
    void noStoredEntryCarriesTheRetiredKeyAndRevisionsKeepIt() throws SQLException {
        assertThat(scalar(DATABASE, "SELECT count(*) FROM table_definition WHERE access -> 'sensitive' IS NOT NULL")).isEqualTo("0");
        assertThat(scalar(DATABASE, "SELECT access = '" + CLEARED_ACCESS + "'::jsonb FROM table_definition_aud WHERE name = 'mc_cleared'"))
                .isEqualTo("t");
        assertThat(scalar(DATABASE, "SELECT count(*) FROM audit_activity")).as("no activity is recorded").isEqualTo("0");
    }

    @Test
    void listThatWouldEndEmptyFailsTheMigrationAndConvertsNothing() throws SQLException {
        assertThat(failure).as("the migration failed").isNotNull()
                .contains("'X'").contains("'mf_only_sensitive'");
        assertThat(scalar(FAILING, "SELECT access::text || ' ' || column_policies::text || ' ' || access_generation"
                + " FROM table_definition WHERE name = 'mf_first'"))
                .as("the table converted before the failing one is rolled back")
                .isEqualTo(json("{\"read\": [\"R\"], \"sensitive\": [\"S\"]}") + " {} 1");
        assertThat(scalar(FAILING, "SELECT count(*) FROM flyway_schema_history WHERE version = '71' AND success")).isEqualTo("0");
    }

    /** {@code text} as PostgreSQL prints the jsonb it parses to. */
    private static String json(String text) throws SQLException {
        return scalar(DATABASE, "SELECT '" + text + "'::jsonb::text");
    }

    private static String scalar(String database, String sql) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).as("a row for %s", sql).isTrue();
            return rs.getString(1);
        }
    }

    private static void execute(String database, String sql) throws SQLException {
        try (Connection connection = connect(database); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void recreate(String database) throws SQLException {
        drop(database);
        try (Connection admin = DriverManager.getConnection(PostgresContainerSupport.jdbcUrl(),
                        PostgresContainerSupport.username(), PostgresContainerSupport.password());
                Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }
    }

    private static void drop(String database) throws SQLException {
        try (Connection admin = DriverManager.getConnection(PostgresContainerSupport.jdbcUrl(),
                        PostgresContainerSupport.username(), PostgresContainerSupport.password());
                Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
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
