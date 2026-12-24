package com.epam.aidial.analytics.integration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Drives {@code V72__pull_pipeline.sql} over rows stored before it, then probes the checks it changes in SQL. */
class PullPipelineMigrationTest {

    private static final String DATABASE = "pull_pipeline_probe";

    private static MigrationDatabase database;
    private static String rollupBefore;

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        database = MigrationDatabase.create(DATABASE);
        database.migrateTo("71");
        execute("INSERT INTO table_definition (name, type, status) VALUES ('pm_events', 'SOURCE', 'ACTIVE'),"
                + " ('pm_rollup', 'SOURCE', 'ACTIVE'), ('pm_budgets', 'SOURCE', 'ACTIVE'), ('pm_groups', 'SOURCE', 'ACTIVE'),"
                + " ('pm_other', 'SOURCE', 'ACTIVE')");
        execute(row("pm-rollup", "AGGREGATE", "pm_rollup", "'pm_events'", "'SCHEDULE'", "'0 */5 * * * *'", "NULL"));
        rollupBefore = rollup();
        database.migrateTo("72");
    }

    @AfterAll
    static void drop() throws SQLException {
        database.close();
    }

    @Test
    void existingRowIsUnchanged() throws SQLException {
        assertThat(rollup()).isEqualTo(rollupBefore);
        assertThat(scalar("SELECT last_completed_at FROM pipeline WHERE name = 'pm-rollup'")).isNull();
    }

    @Test
    void armedPullRowNeedsNoInput() throws SQLException {
        execute(row("pm-budgets", "PULL", "pm_budgets", "NULL", "'SCHEDULE'", "'0 */5 * * * *'", "NULL"));
        assertThat(scalar("SELECT enabled::text FROM pipeline WHERE name = 'pm-budgets'")).isEqualTo("true");
    }

    @Test
    void pullRowWithGroupTriggerIsRefused() {
        assertThatThrownBy(() -> execute(row("pm-groups", "PULL", "pm_groups", "NULL", "'GROUP'", "NULL", "'chat_id'")))
                .hasMessageContaining("pipeline_pull_is_scheduled");
    }

    @Test
    void armedAggregateRowStillNeedsAnInput() {
        assertThatThrownBy(() -> execute(
                row("pm-other", "AGGREGATE", "pm_other", "NULL", "'SCHEDULE'", "'0 */5 * * * *'", "NULL")))
                .hasMessageContaining("violates check constraint");
    }

    @Test
    void completionTimeIsNotMirroredInTheAuditTable() throws SQLException {
        assertThat(scalar("SELECT count(*)::text FROM information_schema.columns WHERE table_name = 'pipeline_aud'"
                + " AND column_name = 'last_completed_at'")).isEqualTo("0");
    }

    @Test
    void pullSourcesSettingIsAdmitted() throws SQLException {
        execute("INSERT INTO instance_setting (name, value, updated_at) VALUES ('pull-sources', '{\"sources\":[]}', now())");
        assertThatThrownBy(() -> execute(
                "INSERT INTO instance_setting (name, value, updated_at) VALUES ('other', '{}', now())"))
                .hasMessageContaining("instance_setting_name_check");
    }

    private static String rollup() throws SQLException {
        return scalar("SELECT concat_ws('|', kind, target, input_table, spec, trigger_kind, trigger_cron, enabled, generation)"
                + " FROM pipeline WHERE name = 'pm-rollup'");
    }

    private static String row(String name, String kind, String target, String input, String triggerKind, String cron,
            String groupBy) {
        return "INSERT INTO pipeline (name, kind, target, input_table, spec, trigger_kind, trigger_cron, trigger_group_by,"
                + " enabled, generation, has_more, rebuilt_at, created_at, updated_at) VALUES ('" + name + "', '" + kind
                + "', '" + target + "', " + input + ", '{}'::jsonb, " + triggerKind + ", " + cron + ", " + groupBy
                + ", true, 1, false, now(), now(), now())";
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String scalar(String sql) throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            assertThat(rs.next()).as("a row for %s", sql).isTrue();
            return rs.getString(1);
        }
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(PostgresContainerSupport.jdbcUrlFor(DATABASE), PostgresContainerSupport.username(),
                PostgresContainerSupport.password());
    }
}
