package com.epam.aidial.analytics.service.query.repository;

import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.ClickHouseClientWrapper;
import com.epam.aidial.analytics.clickhouse.FinalSettings;
import com.epam.aidial.analytics.clickhouse.StatementTag;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaRouter;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaRouterStubs;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaScope;
import com.epam.aidial.analytics.configuration.QueryDslConfiguration;
import com.epam.aidial.analytics.configuration.QueryStreamProperties;
import com.epam.aidial.analytics.configuration.RequestBodyRebuildProperties;
import com.epam.aidial.analytics.service.query.ComputedFields;
import com.epam.aidial.analytics.service.query.DialUsageLogTestModel;
import com.epam.aidial.analytics.service.query.EnrichmentJoin;
import com.epam.aidial.analytics.service.query.QueryEntityModel;
import com.epam.aidial.analytics.service.query.QueryFieldBinding;
import com.epam.aidial.analytics.service.query.model.FieldExpr;
import com.epam.aidial.analytics.service.query.model.OffsetPage;
import com.epam.aidial.analytics.service.query.model.OutputColumn;
import com.epam.aidial.analytics.service.query.model.QueryMode;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.rebuild.ComputedFieldCompleter;
import com.epam.aidial.analytics.service.query.rebuild.RequestChainReader;
import com.epam.aidial.analytics.service.query.translate.ExprTranslator;
import com.epam.aidial.analytics.service.query.translate.FilterTranslator;
import com.epam.aidial.analytics.service.query.translate.StructuredQueryBuilder;
import com.epam.aidial.analytics.service.query.translate.ValueExprToObjectMapper;
import com.epam.aidial.analytics.service.security.RowPolicyFilter;
import com.epam.aidial.analytics.service.security.RowPolicyFilterStubs;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SelectQuery;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Slice coverage of the deduplication {@link StructuredQueryExecutor} attaches. A user read — the row query
 * and its {@code count(*)} total, a composite statement — carries no {@code final} setting: {@code FINAL} is
 * rendered into its SQL where the query reads final, and
 * {@code do_not_merge_across_partitions_select_final = 1} is added exactly when it reads a partition-local
 * entity final. A pipeline read (every scan) carries {@code final = 1}, plus the partition switch when its
 * model is partition-local. Uses the real translation stack (builder + connection-less CLICKHOUSE render context)
 * and mocks only the client wrapper, capturing the {@link QuerySettings} the executor passes.
 */
@ExtendWith(MockitoExtension.class)
class StructuredQueryExecutorTest {

    /** Pipeline statements run only inside a pipeline run; each test drives one as if inside it. */
    private ReplicaScope.Binding pipelineRun;

    @BeforeEach
    void bindPipelineRun() {
        pipelineRun = ReplicaRouterStubs.pipelineRun();
    }

    @AfterEach
    void unbindPipelineRun() {
        pipelineRun.close();
    }

    /** The key {@code QuerySettings.serverSetting("final", ...)} stores under in {@code getAllSettings()}. */
    private static final String FINAL_KEY = FinalSettings.FINAL_KEY;

    /** The key the per-partition merge switch is stored under. */
    private static final String NO_MERGE_KEY = FinalSettings.NO_MERGE_ACROSS_PARTITIONS_KEY;

    private final DSLContext ctx = new QueryDslConfiguration().clickhouseRenderContext();
    private final QueryEntityModel model = DialUsageLogTestModel.model();
    /** The shipped entity as the catalog describes it: its source is upsert_by_key, so it may be read FINAL. */
    private final QueryEntityModel collapsing = collapsing(model);
    private final StructuredQueryBuilder builder = newBuilder();

    @Mock
    private ClickHouseClientWrapper clickHouse;

    private static QueryEntityModel collapsing(QueryEntityModel m) {
        return new QueryEntityModel(m.entity(), m.table(), m.bindings(), m.enrichments(), m.baseSchema(), m.tagOrder(),
                m.partitionLocal(), true);
    }

    /** Where the executors below count their completed computed-field rows. */
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    /** An executor over the mocked client whose rebuild statements go through that client too. */
    private StructuredQueryExecutor executor(StructuredQueryBuilder queryBuilder, RowPolicyFilter rowPolicies) {
        return new StructuredQueryExecutor(queryBuilder, ctx, clickHouse, rowPolicies, ReplicaRouterStubs.inPlace(),
                new ComputedFieldCompleter(new RequestChainReader(clickHouse), new RequestBodyRebuildProperties(8, 100), meters),
                QueryStreamProperties.DEFAULTS);
    }

    private List<String> sqlOfEveryStatement(int statements) {
        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(clickHouse, times(statements)).query(sql.capture(), any(QuerySettings.class));
        return sql.getAllValues();
    }

    private static StructuredQueryBuilder newBuilder() {
        ExprTranslator expr = new ExprTranslator(new ValueExprToObjectMapper());
        return new StructuredQueryBuilder(expr, new FilterTranslator(expr));
    }

    /** Row mode with include_total, which forces both executions: the row query and the count(*) total query. */
    private static StructuredQuery rowQueryWithTotal() {
        return new StructuredQuery(
                DialUsageLogTestModel.ENTITY,
                null,
                QueryMode.ROW,
                false,
                List.of(new OutputColumn(new FieldExpr("project_id"), null)),
                null,
                null,
                null,
                new OffsetPage(0L, 10, true));
    }

    private SelectQuery<Record> scanStatement() {
        final SelectQuery<Record> scan = ctx.selectQuery();
        scan.addFrom(DSL.table(DSL.name("dial_usage_log")));
        scan.addSelect(DSL.field(DSL.name("dial_usage_log", "project_id")));
        return scan;
    }

    private List<Map<String, Object>> settingsOfEveryStatement(int statements) {
        final ArgumentCaptor<QuerySettings> settings = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse, never()).query(anyString());
        verify(clickHouse, times(statements)).query(anyString(), settings.capture());
        return settings.getAllValues().stream().map(QuerySettings::getAllSettings).toList();
    }

    /**
     * A streamed read hands its rows over in groups of {@code batchRows} as they arrive, each row carrying every output
     * column (a cell the record left out reads null), and runs the statement under a query id of its own with no page
     * of its own.
     */
    @Test
    void streamHandsRowsOverInGroupsWithEveryOutputColumnSeeded() {
        willAnswer(inv -> {
            final Consumer<Map<String, Object>> row = inv.getArgument(2);
            for (int i = 0; i < 4; i++) {
                row.accept(Map.of("project_id", "p" + i));
            }
            row.accept(Map.of());
            return null;
        }).given(clickHouse).stream(anyString(), any(QuerySettings.class), any());
        final List<List<Map<String, Object>>> groups = new ArrayList<>();

        executor(builder, RowPolicyFilterStubs.inert()).stream(collapsing, new StructuredQuery(DialUsageLogTestModel.ENTITY,
                null, QueryMode.ROW, false, List.of(new OutputColumn(new FieldExpr("project_id"), null)), null, null, null, null),
                new QuerySettings(), 2, rows -> groups.add(List.copyOf(rows)));

        assertThat(groups).extracting(List::size).containsExactly(2, 2, 1);
        assertThat(groups.get(2).getFirst()).containsEntry("project_id", null);
        final ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<QuerySettings> settings = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).stream(sql.capture(), settings.capture(), any());
        assertThat(sql.getValue()).doesNotContainIgnoringCase(" limit ");
        assertThat(settings.getValue().getQueryId()).startsWith("adas-query-stream-");
    }

    /** A streamed CSV export writes its header from these, so they come before any group, also for an empty result. */
    @Test
    void streamHandsOutTheOutputColumnNamesBeforeTheStatementEvenWhenNoRowArrives() {
        final List<String> events = new ArrayList<>();
        willAnswer(inv -> {
            events.add("statement");
            return null;
        }).given(clickHouse).stream(anyString(), any(QuerySettings.class), any());

        executor(builder, RowPolicyFilterStubs.inert()).stream(collapsing, new StructuredQuery(DialUsageLogTestModel.ENTITY,
                null, QueryMode.ROW, false, List.of(new OutputColumn(new FieldExpr("project_id"), null)), null, null, null, null),
                new QuerySettings(), 2, new StructuredQueryExecutor.BatchSink() {
                    @Override
                    public void columns(List<String> names) {
                        events.add("columns " + names);
                    }

                    @Override
                    public void batch(List<Map<String, Object>> rows) {
                        events.add("batch");
                    }
                });

        assertThat(events).containsExactly("columns [project_id]", "statement");
    }

    // ---- streamed groups: bounded by rows and by estimated size ----

    /** The executors here size their groups as the defaults do, unless a test says otherwise. */
    private static final long CAP = QueryStreamProperties.DEFAULTS.groupMaxBytes();

    private static final int START_ROWS = QueryStreamProperties.DEFAULTS.rebuiltGroupStartRows();

    /** One MiB as {@link StructuredQueryExecutor#estimate} reckons it: an eighth of the default group cap. */
    private static final String MIB = "x".repeat((int) (CAP / 8));

    private static final String STATUS = "dial_usage_log_payload.request_body_rebuild";

    /** Streams {@code values} through {@code select} as ClickHouse would, and returns the groups the sink received. */
    private List<List<Map<String, Object>>> streamedGroups(StructuredQueryExecutor executor, SelectQuery<Record> select, int batchRows,
            List<Map<String, Object>> values) {
        willAnswer(inv -> {
            final Consumer<Map<String, Object>> row = inv.getArgument(2);
            values.forEach(row);
            return null;
        }).given(clickHouse).stream(anyString(), any(QuerySettings.class), any());
        final List<List<Map<String, Object>>> groups = new ArrayList<>();
        executor.streamComposite(select, new QuerySettings(), false, batchRows, rows -> groups.add(List.copyOf(rows)));
        return groups;
    }

    private static List<Map<String, Object>> projects(List<String> ids) {
        return ids.stream().<Map<String, Object>>map(id -> Map.of("project_id", id)).toList();
    }

    /** An executor whose completer replaces every cell of {@code column} with {@code completed}, standing in for the rebuild. */
    private StructuredQueryExecutor completingTo(String column, String completed) {
        return completingBy(column, body -> completed);
    }

    /** As {@link #completingTo}, but each cell of {@code column} becomes what {@code rebuild} makes of its stored body. */
    private StructuredQueryExecutor completingBy(String column, UnaryOperator<String> rebuild) {
        return completingBy(column, rebuild, QueryStreamProperties.DEFAULTS);
    }

    /** As {@link #completingBy(String, UnaryOperator)}, sizing its groups by {@code limits}. */
    private StructuredQueryExecutor completingBy(String column, UnaryOperator<String> rebuild, QueryStreamProperties limits) {
        final ComputedFieldCompleter completer = mock(ComputedFieldCompleter.class);
        willAnswer(inv -> {
            inv.<List<Map<String, Object>>>getArgument(1).forEach(row -> row.put(column, rebuild.apply((String) ((Object[]) row.get(column))[0])));
            return null;
        }).given(completer).complete(any(), any(), any(), any());
        return new StructuredQueryExecutor(builder, ctx, clickHouse, RowPolicyFilterStubs.inert(), ReplicaRouterStubs.inPlace(), completer, limits);
    }

    /** Rows of {@code select}'s two columns: a short project id and a stand-in cell whose stored body is {@code body}. */
    private static List<Map<String, Object>> standInRows(int count, String column, String body) {
        final List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(Map.of("project_id", "p" + i, column, new Object[] {body, "00000000-0000-4000-8000-000000000001",
                    List.of("00000000-0000-4000-8000-000000000001"), 0, 20260302L}));
        }
        return rows;
    }

    @Test
    void heavyRowsEndTheirGroupAtTheByteCapBeforeItsRowBound() {
        final List<List<Map<String, Object>>> groups = streamedGroups(executor(builder, RowPolicyFilterStubs.inert()), scanStatement(),
                1024, projects(Collections.nCopies(20, MIB)));

        assertThat(groups).extracting(List::size).containsExactly(8, 8, 4);
    }

    @Test
    void oneRowAboveTheCapIsDeliveredAloneWithTheRowsAroundItIntact() {
        final String oversized = "y".repeat((int) CAP + 1);

        final List<List<Map<String, Object>>> groups = streamedGroups(executor(builder, RowPolicyFilterStubs.inert()), scanStatement(),
                1024, projects(List.of("p0", "p1", oversized, "p3", "p4")));

        assertThat(groups).extracting(group -> group.stream().map(row -> row.get("project_id")).toList())
                .containsExactly(List.of("p0", "p1"), List.of(oversized), List.of("p3", "p4"));
    }

    @Test
    void lightRowsStillArriveInGroupsOfTheirRowBound() {
        final List<String> ids = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            ids.add("p" + i);
        }

        final List<List<Map<String, Object>>> groups = streamedGroups(executor(builder, RowPolicyFilterStubs.inert()), scanStatement(),
                1024, projects(ids));

        assertThat(groups).extracting(List::size).containsExactly(1024, 1024, 452);
        assertThat(groups.stream().flatMap(List::stream).map(row -> row.get("project_id")).toList()).isEqualTo(ids);
    }

    /**
     * A rebuilt body exists only once its group is completed, so the first group is small, and a group whose rows completed
     * large weighs the next group's rows by that average: kilobyte stand-ins rebuilt to a MiB each end the next group at
     * about eight rows under the default cap.
     */
    @Test
    void rebuiltBodyKeepsTheFirstGroupSmallAndWeighsLaterRowsByThePreviousAverage() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingTo(FULL, MIB), select, 1024,
                standInRows(100, FULL, "z".repeat(1024)));

        assertThat(groups.getFirst()).hasSize(START_ROWS);
        assertThat(groups.subList(1, groups.size())).allSatisfy(group -> assertThat(group).hasSizeBetween(1, 8));
        assertThat(groups.stream().flatMap(List::stream).map(row -> row.get("project_id")).toList())
                .isEqualTo(IntStream.range(0, 100).mapToObj(i -> "p" + i).toList());
    }

    /**
     * Rows stored whole rebuild to what they store, so their group does not grow; small delta rows after them rebuild to
     * their conversation's history. Weighed by the previous group's average completed row, the delta group stays small
     * instead of filling its row bound.
     */
    @Test
    void deltaRowsAfterWholeStoredRowsStayInSmallGroups() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final String whole = "w".repeat(256 << 10);
        final String history = "h".repeat(256 << 10);
        final List<Map<String, Object>> rows = new ArrayList<>(standInRows(START_ROWS, FULL, whole));
        rows.addAll(standInRows(100, FULL, "d".repeat(1024)));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingBy(FULL, body -> body.equals(whole) ? whole : history),
                select, 1024, rows);

        assertThat(groups.getFirst()).hasSize(START_ROWS);
        assertThat(groups.subList(1, groups.size())).allSatisfy(group -> assertThat(group).hasSizeBetween(1, 32));
    }

    /** The average is the previous group's alone: after a group whose rows completed small, the next group fills its row bound again. */
    @Test
    void groupAfterSmallCompletedRowsCanBeLargeAgain() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final String big = "b".repeat(1024);
        final List<Map<String, Object>> rows = new ArrayList<>(standInRows(START_ROWS, FULL, big));
        rows.addAll(standInRows(200, FULL, "s".repeat(1024)));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingBy(FULL, body -> body.equals(big) ? MIB : "s"), select, 64, rows);

        assertThat(groups.getFirst()).hasSize(START_ROWS);
        assertThat(groups.get(1)).hasSizeBetween(1, 8);
        assertThat(groups.get(2)).hasSize(64);
    }

    /**
     * A row with no body completes to null and says nothing of what later rows rebuild to: a group of such rows measures
     * nothing, so the group after it is still held to the small first-group size, and only its bodies set the average.
     */
    @Test
    void groupWithNoBodyLeavesTheNextGroupSmall() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final String history = "h".repeat(256 << 10);
        final List<Map<String, Object>> rows = new ArrayList<>(standInRows(START_ROWS, FULL, null));
        rows.addAll(standInRows(100, FULL, "d".repeat(1024)));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingBy(FULL, body -> body == null ? null : history), select, 1024, rows);

        assertThat(groups.get(0)).hasSize(START_ROWS);
        assertThat(groups.get(1)).hasSize(START_ROWS);
        assertThat(groups.subList(2, groups.size())).allSatisfy(group -> assertThat(group).hasSizeBetween(1, 32));
    }

    /**
     * A group of rows with no body after a measured group measures nothing, so the earlier average stays: the delta rows
     * after it are still counted at the first group's average and stay in small groups instead of filling the row bound.
     */
    @Test
    void earlierAverageSurvivesGroupWithNoBody() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final List<Map<String, Object>> rows = new ArrayList<>(standInRows(START_ROWS, FULL, "w"));
        rows.addAll(standInRows(7, FULL, null));
        rows.addAll(standInRows(50, FULL, "d"));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingBy(FULL, body -> body == null ? null : MIB), select, 1024, rows);

        assertThat(groups.getFirst()).hasSize(START_ROWS);
        assertThat(groups.subList(1, groups.size())).allSatisfy(group -> assertThat(group).hasSizeBetween(1, 8));
        assertThat(groups.stream().mapToInt(List::size).sum()).isEqualTo(rows.size());
    }

    /** Configured values replace the defaults: a smaller byte cap ends groups earlier, and the start rows size the unmeasured group. */
    @Test
    void configuredGroupLimitsAreHonoured() {
        final QueryStreamProperties limits = new QueryStreamProperties(CAP / 4, 4);
        final StructuredQueryExecutor plain = new StructuredQueryExecutor(builder, ctx, clickHouse, RowPolicyFilterStubs.inert(),
                ReplicaRouterStubs.inPlace(), mock(ComputedFieldCompleter.class), limits);

        assertThat(streamedGroups(plain, scanStatement(), 1024, projects(Collections.nCopies(10, MIB))))
                .extracting(List::size).containsExactly(2, 2, 2, 2, 2);
        // Rows of one and a half MiB: a second one would pass the configured cap, so each is a group; the default would take all four.
        assertThat(streamedGroups(plain, scanStatement(), 1024, projects(Collections.nCopies(4, MIB + MIB.substring(MIB.length() / 2)))))
                .extracting(List::size).containsExactly(1, 1, 1, 1);

        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        assertThat(streamedGroups(completingBy(FULL, body -> "s", limits), select, 64, standInRows(100, FULL, "z")))
                .extracting(List::size).containsExactly(4, 64, 32);
    }

    /** The status of a rebuild is a short word, so a statement projecting it alone pays no small first group. */
    @Test
    void rebuildStatusAloneStreamsNoSmallFirstGroup() {
        final SelectQuery<Record> select = scanStatement();
        select.addSelect(ComputedFields.REQUEST_BODY_REBUILD.standIn(ComputedFields.TABLE).as(STATUS));

        final List<List<Map<String, Object>>> groups = streamedGroups(completingTo(STATUS, "stored"), select, 32,
                standInRows(40, STATUS, "z"));

        assertThat(groups).extracting(List::size).containsExactly(32, 8);
    }

    @Test
    void rowQueryAndCountQueryBothDeduplicateInsideEachPartitionForPartitionLocalEntity() {
        // The shipped dial_usage_log entity read final (an absent `final` over a collapsing source): FINAL is in
        // both statements' SQL, not in a setting, and every table the entity can reach keeps a key's versions in
        // one partition, so both dedupe per partition — which is what lets ClickHouse keep pruning partitions
        // under FINAL instead of merging every part of the payload table.
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());

        executor(builder, RowPolicyFilterStubs.inert()).execute(collapsing, rowQueryWithTotal());

        assertThat(settingsOfEveryStatement(2)).allSatisfy(s -> assertThat(s)
                .doesNotContainKey(FINAL_KEY)
                .containsEntry(NO_MERGE_KEY, "1"));
        assertThat(sqlOfEveryStatement(2)).allSatisfy(sql -> assertThat(sql).contains("\"dial_usage_log\" FINAL"));
    }

    @Test
    void crossPartitionEntityWithholdsThePartitionLocalSetting() {
        // The catalog could not vouch for one of the entity's tables: FINAL stays, the merge scope stays
        // global — slower, never wrong — on every statement of the read.
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());

        executor(builder, RowPolicyFilterStubs.inert())
                .execute(collapsing(DialUsageLogTestModel.crossPartitionModel()), rowQueryWithTotal());

        assertThat(settingsOfEveryStatement(2)).allSatisfy(s -> assertThat(s)
                .doesNotContainKey(FINAL_KEY)
                .doesNotContainKey(NO_MERGE_KEY));
        assertThat(sqlOfEveryStatement(2)).allSatisfy(sql -> assertThat(sql).contains(" FINAL"));
    }

    @Test
    void rawReadCarriesNeitherFinalNorThePartitionSwitch() {
        // `"final": false` over a partition-local entity: nothing is read under FINAL, so the partition switch,
        // which only affects FINAL reads, is not attached either.
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());

        executor(builder, RowPolicyFilterStubs.inert()).execute(collapsing, rowQueryWithTotal().withFinalRead(false));

        assertThat(settingsOfEveryStatement(2)).allSatisfy(s -> assertThat(s)
                .doesNotContainKey(FINAL_KEY)
                .doesNotContainKey(NO_MERGE_KEY));
        assertThat(sqlOfEveryStatement(2)).allSatisfy(sql -> assertThat(sql).doesNotContain("FINAL"));
    }

    @Test
    void forcedBuilderReadsFinalWhateverTheQuerySays() {
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());
        final ExprTranslator expr = new ExprTranslator(new ValueExprToObjectMapper());
        final StructuredQueryBuilder forced = new StructuredQueryBuilder(expr, new FilterTranslator(expr), true);

        executor(forced, RowPolicyFilterStubs.inert()).execute(collapsing, rowQueryWithTotal().withFinalRead(false));

        assertThat(settingsOfEveryStatement(2)).allSatisfy(s -> assertThat(s).containsEntry(NO_MERGE_KEY, "1"));
        assertThat(sqlOfEveryStatement(2)).allSatisfy(sql -> assertThat(sql).contains("\"dial_usage_log\" FINAL"));
    }

    @Test
    void callerSettingsMergeOverTheStandingFinalSetting() {
        // A caller adds to the deduplication rather than replacing it. A budget that silently dropped
        // final=1 would change what the preview *reports*, not just what it costs — and the numbers would
        // be wrong in the direction of showing more rows than any read of the same data returns.
        executor(builder, RowPolicyFilterStubs.inert())
                .executeScan(scanStatement(), new QuerySettings().serverSetting("max_execution_time", "30"));

        final ArgumentCaptor<QuerySettings> settings = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).query(anyString(), settings.capture());
        assertThat(settings.getValue().getAllSettings())
                .containsEntry(FINAL_KEY, "1")
                .containsEntry("clickhouse_setting_max_execution_time", "30");
    }

    @Test
    void scanWithoutCallerSettingsStillDeduplicates() {
        executor(builder, RowPolicyFilterStubs.inert()).executeScan(scanStatement());

        final ArgumentCaptor<QuerySettings> settings = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).query(anyString(), settings.capture());
        assertThat(settings.getValue().getAllSettings()).containsEntry(FINAL_KEY, "1");
    }

    /**
     * A pipeline read reaches ClickHouse through the settings-carrying call with its query id intact: the
     * no-settings {@code query(String)} would drop the budget and the id together.
     */
    @Test
    void pipelineReadCarriesItsQueryIdThroughTheSettingsCall() {
        executor(builder, RowPolicyFilterStubs.inert())
                .executeScan(scanStatement(), new QuerySettings().setQueryId("adas-p1-scan-1"), model);

        final ArgumentCaptor<QuerySettings> settings = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse, never()).query(anyString());
        verify(clickHouse).query(anyString(), settings.capture());
        assertThat(settings.getValue().getQueryId()).isEqualTo("adas-p1-scan-1");
    }

    @Test
    void modelAwareScanFollowsTheModelsPartitionLocality() {
        final StructuredQueryExecutor executor = executor(builder, RowPolicyFilterStubs.inert());

        executor.executeScan(scanStatement(), new QuerySettings(), model);
        executor.executeScan(scanStatement(), new QuerySettings(), DialUsageLogTestModel.crossPartitionModel());

        final List<Map<String, Object>> sent = settingsOfEveryStatement(2);
        assertThat(sent.get(0)).containsEntry(FINAL_KEY, "1").containsEntry(NO_MERGE_KEY, "1");
        assertThat(sent.get(1)).containsEntry(FINAL_KEY, "1").doesNotContainKey(NO_MERGE_KEY);
    }

    @Test
    void entryPointsWithoutModelStayCrossPartition() {
        // No model, no claim: the model-less scans keep final=1 alone, and the two-argument composite — a user
        // read, whose FINAL lives in its SQL — carries nothing. A composite plan asserts partition locality
        // explicitly, having ANDed it over every entity it reads final.
        final StructuredQueryExecutor executor = executor(builder, RowPolicyFilterStubs.inert());

        executor.executeScan(scanStatement());
        executor.executeScan(scanStatement(), new QuerySettings());
        executor.executeComposite(scanStatement(), new QuerySettings());
        executor.executeComposite(scanStatement(), new QuerySettings(), true);

        final List<Map<String, Object>> sent = settingsOfEveryStatement(4);
        assertThat(sent.subList(0, 2)).allSatisfy(s -> assertThat(s)
                .containsEntry(FINAL_KEY, "1")
                .doesNotContainKey(NO_MERGE_KEY));
        assertThat(sent.get(2)).doesNotContainKey(FINAL_KEY).doesNotContainKey(NO_MERGE_KEY);
        assertThat(sent.get(3)).doesNotContainKey(FINAL_KEY).containsEntry(NO_MERGE_KEY, "1");
    }

    @Test
    void pageNamesItsProjectedColumnsEvenWithNoRows() {
        // The CSV endpoints emit a header from the page's columns; with no rows there is no row to read
        // the key set from, so the page itself must carry the projection — for the DSL page and the
        // composite (execute-sql) page alike.
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());
        final StructuredQueryExecutor executor = executor(builder, RowPolicyFilterStubs.inert());
        final StructuredQuery aliased = new StructuredQuery(
                DialUsageLogTestModel.ENTITY,
                null,
                QueryMode.ROW,
                false,
                List.of(new OutputColumn(new FieldExpr("project_id"), "project"),
                        new OutputColumn(new FieldExpr("deployment"), null)),
                null,
                null,
                null,
                null);

        final QueryResultPage page = executor.execute(model, aliased);
        final QueryResultPage composite = executor.executeComposite(scanStatement(), new QuerySettings());

        assertThat(page.rows()).isEmpty();
        assertThat(page.columns()).containsExactly("project", "deployment");
        assertThat(composite.rows()).isEmpty();
        assertThat(composite.columns()).containsExactly("project_id");
    }

    @Test
    void userReadsCarryTheRowPolicyFilterAndPipelineScansNever() {
        // The one chokepoint every user surface (DSL, SQL, CSV, Flight) executes through: the row query and its
        // total carry the caller's filter, a composite statement does too, and a pipeline scan never asks.
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of());
        final RowPolicyFilter confining = org.mockito.Mockito.mock(RowPolicyFilter.class);
        given(confining.apply(any(QuerySettings.class))).willAnswer(inv ->
                ((QuerySettings) inv.getArgument(0)).serverSetting(RowPolicyFilter.SETTING, "{'default.t':'1 = 0'}"));
        final StructuredQueryExecutor executor = executor(builder, confining);
        final String filterKey = com.clickhouse.client.api.ClientConfigProperties.serverSetting(RowPolicyFilter.SETTING);

        executor.execute(collapsing, rowQueryWithTotal());
        executor.executeComposite(scanStatement(), new QuerySettings());
        executor.executeScan(scanStatement(), new QuerySettings(), collapsing);

        final List<Map<String, Object>> sent = settingsOfEveryStatement(4);
        assertThat(sent.subList(0, 3)).allSatisfy(s -> assertThat(s).containsEntry(filterKey, "{'default.t':'1 = 0'}"));
        assertThat(sent.get(3)).doesNotContainKey(filterKey);
        verify(confining, times(2)).apply(any(QuerySettings.class));
    }

    /** A pipeline scan outside a pipeline run would execute on the primary rather than the run's home. */
    @Test
    void pipelineScanOutsidePipelineRunIsRefused() {
        pipelineRun.close();
        assertThatThrownBy(() -> executor(builder, RowPolicyFilterStubs.inert()).executeScan(scanStatement()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outside a pipeline run");
    }

    // ---- computed fields: the rebuild shares the read's wall-clock ceiling ----

    private static final String FULL = "dial_usage_log_payload.request_body_full";
    private static final String DELTA = "{\"messages\":[{\"content\":\"u2\",\"role\":\"user\"}]}";

    private StructuredQueryExecutor rebuildingExecutor() {
        return executor(builder, RowPolicyFilterStubs.inert());
    }

    /** A page row whose stand-in cell is a delta with a parent, so completing it needs a rebuild statement. */
    private static GenericRecord deltaRow() {
        final GenericRecord record = mock(GenericRecord.class);
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put(FULL, new Object[] {DELTA, "00000000-0000-4000-8000-000000000001", List.of("00000000-0000-4000-8000-000000000001"), null,
                20260302L});
        given(record.getValues()).willReturn(values);
        return record;
    }

    @Test
    void spentBudgetIssuesNoRebuildStatement() {
        // A one-second ceiling has less than a second left as soon as the scan returns. Floored per statement, as the
        // total count's remainder is, every rebuild statement would get a fresh second, and their number, not the
        // budget, would bound how long the read takes.
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of(row));

        final List<Map<String, Object>> rows = rebuildingExecutor()
                .executeScan(scan, new QuerySettings().serverSetting("max_execution_time", "1"), model);

        verify(clickHouse, never()).query(anyString(), anyMap(), any(QuerySettings.class));
        assertThat(rows.getFirst()).containsEntry(FULL, DELTA);
    }

    /**
     * A stream re-run on the primary gives its rebuild statements what is left of the ceiling: the attempt's start
     * already carries what the failed attempt spent, so reducing the settings by it as well would take it off twice.
     */
    @Test
    @SuppressWarnings("unchecked")
    void streamRerunLeavesItsRebuildTheCeilingLessWhatWasSpentOnce() {
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final Map<String, Object> values = deltaRow().getValues();
        willAnswer(inv -> {
            final Consumer<Map<String, Object>> row = inv.getArgument(2);
            row.accept(values);
            return null;
        }).given(clickHouse).stream(anyString(), any(QuerySettings.class), any());
        final ReplicaRouter rerun = mock(ReplicaRouter.class);
        given(rerun.queryWithin(any(), any()))
                .willAnswer(call -> ((Function<Duration, Object>) call.getArgument(0)).apply(Duration.ofSeconds(10)));

        new StructuredQueryExecutor(builder, ctx, clickHouse, RowPolicyFilterStubs.inert(), rerun,
                new ComputedFieldCompleter(new RequestChainReader(clickHouse), new RequestBodyRebuildProperties(8, 100), meters),
                QueryStreamProperties.DEFAULTS)
                .streamComposite(scan, new QuerySettings().serverSetting("max_execution_time", "20"), false, 2, rows -> { });

        final ArgumentCaptor<QuerySettings> rebuild = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).query(anyString(), anyMap(), rebuild.capture());
        assertThat(Long.parseLong(rebuild.getValue().getAllSettings().get("clickhouse_setting_max_execution_time").toString()))
                .as("20 s ceiling, 10 s spent by the failed attempt").isBetween(8L, 10L);
    }

    @Test
    void pipelineRebuildStatementsCarryTheirOwnPipelineQueryId() {
        // Every statement run on a pipeline's behalf is attributable in system.query_log: the rebuild statements a scan's
        // computed field costs get fresh adas-{pipeline}-{stage}-rebuild-{uuid} ids, never the scan's own id and never
        // none. The MDC keeps the scan's id, which the call's outcome line reports.
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of(row));
        final StatementTag tag = new StatementTag("p1", "group-project");
        final QuerySettings settings = new QuerySettings().serverSetting("max_execution_time", "30");
        try {
            final String scanId = tag.applyTo(settings);

            rebuildingExecutor().executeScan(scan, settings, model, tag);

            final ArgumentCaptor<QuerySettings> rebuild = ArgumentCaptor.forClass(QuerySettings.class);
            verify(clickHouse).query(anyString(), anyMap(), rebuild.capture());
            assertThat(rebuild.getValue().getQueryId()).startsWith("adas-p1-group-project-rebuild-").isNotEqualTo(scanId);
            assertThat(StatementTag.current()).isEqualTo(scanId);
            assertThat(settings.getQueryId()).isEqualTo(scanId);
        } finally {
            StatementTag.clear();
        }
    }

    @Test
    void untaggedPipelineReadRebuildStatementsCarryTheirOwnQueryId() {
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of(row));

        rebuildingExecutor().executeScan(scan, new QuerySettings().serverSetting("max_execution_time", "30"), model);

        final ArgumentCaptor<QuerySettings> rebuild = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).query(anyString(), anyMap(), rebuild.capture());
        assertThat(rebuild.getValue().getQueryId()).startsWith("adas-pipeline-rebuild-");
    }

    @Test
    void userReadRebuildStatementsCarryTheirOwnQueryId() {
        // A user read's own statement carries no ADAS id, but the rebuild statements it costs run after it and are
        // found in system.query_log by theirs.
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of(row));

        rebuildingExecutor().execute(modelWithComputed(), new StructuredQuery(DialUsageLogTestModel.ENTITY, null, QueryMode.ROW,
                false, List.of(new OutputColumn(new FieldExpr(FULL), null)), null, null, null, new OffsetPage(0L, 10, false)),
                10, new QuerySettings().serverSetting("max_execution_time", "30"));

        final ArgumentCaptor<QuerySettings> rebuild = ArgumentCaptor.forClass(QuerySettings.class);
        verify(clickHouse).query(anyString(), anyMap(), rebuild.capture());
        assertThat(rebuild.getValue().getQueryId()).startsWith("adas-query-rebuild-");
    }

    @Test
    void standInRenderedOutsideTheSelectListIsNeverSent() {
        // The backstop under every validation: a clause that slipped past them would otherwise group, filter or sort
        // by the tuple the stand-in renders in the field's place.
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        scan.addGroupBy(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE));

        assertThatThrownBy(() -> rebuildingExecutor().executeScan(scan, new QuerySettings(), model))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("renders 2 time(s)");
        verify(clickHouse, never()).query(anyString(), any(QuerySettings.class));
    }

    /** The rows a read completed, counted under {@code surface}. */
    private double completedRows(String surface) {
        return meters.find("query.request.rebuild.rows").tag("surface", surface).counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    /** The model with {@code request_body_full} bound, joined on the event, as the query model builds it. */
    private QueryEntityModel modelWithComputed() {
        final Map<String, QueryFieldBinding> bindings = new LinkedHashMap<>(model.bindings());
        bindings.put(FULL, QueryFieldBinding.computed(FULL, ComputedFields.REQUEST_BODY_FULL, ComputedFields.TABLE));
        final EnrichmentJoin join = EnrichmentJoin.keyed(DSL.table(DSL.name(ComputedFields.TABLE)),
                DSL.field(DSL.name("dial_usage_log", "event_id")), DSL.field(DSL.name(ComputedFields.TABLE, "event_id")),
                DSL.field(DSL.name("dial_usage_log", "request_time")), DSL.field(DSL.name(ComputedFields.TABLE, "request_time")),
                Set.of(FULL), null);
        return new QueryEntityModel(model.entity(), model.table(), bindings, List.of(join), List.of(), null, true);
    }

    /**
     * A pipeline read's completions are counted under {@code surface=pipeline} and a user read's under
     * {@code surface=query}, so the pipeline's rebuild cost stays its own series.
     */
    @Test
    void completedRowsAreCountedUnderTheSurfaceThatReadThem() {
        final SelectQuery<Record> scan = scanStatement();
        scan.addSelect(ComputedFields.REQUEST_BODY_FULL.standIn(ComputedFields.TABLE).as(FULL));
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willReturn(List.of(row));
        final StructuredQueryExecutor executor = rebuildingExecutor();

        executor.executeScan(scan, new QuerySettings().serverSetting("max_execution_time", "30"), model,
                new StatementTag("p1", "scan"));
        assertThat(completedRows("pipeline")).isEqualTo(1.0);
        assertThat(completedRows("query")).isZero();

        executor.execute(modelWithComputed(), new StructuredQuery(DialUsageLogTestModel.ENTITY, null, QueryMode.ROW, false,
                List.of(new OutputColumn(new FieldExpr(FULL), null)), null, null, null, new OffsetPage(0L, 10, false)),
                10, new QuerySettings().serverSetting("max_execution_time", "30"));
        assertThat(completedRows("pipeline")).isEqualTo(1.0);
        assertThat(completedRows("query")).isEqualTo(1.0);
    }

    @Test
    void totalCountRunsBeforeTheRebuild() {
        // The count fails the read when it times out; a rebuild short of time only degrades rows, so the count goes first.
        final Map<String, QueryFieldBinding> bindings = new LinkedHashMap<>(model.bindings());
        bindings.put(FULL, QueryFieldBinding.computed(FULL, ComputedFields.REQUEST_BODY_FULL, ComputedFields.TABLE));
        final EnrichmentJoin join = EnrichmentJoin.keyed(DSL.table(DSL.name(ComputedFields.TABLE)),
                DSL.field(DSL.name("dial_usage_log", "event_id")), DSL.field(DSL.name(ComputedFields.TABLE, "event_id")),
                DSL.field(DSL.name("dial_usage_log", "request_time")), DSL.field(DSL.name(ComputedFields.TABLE, "request_time")),
                Set.of(FULL), null);
        final QueryEntityModel withComputed = new QueryEntityModel(model.entity(), model.table(), bindings, List.of(join), List.of(), null,
                true);
        final StructuredQuery query = new StructuredQuery(DialUsageLogTestModel.ENTITY, null, QueryMode.ROW, false,
                List.of(new OutputColumn(new FieldExpr(FULL), null)), null, null, null, new OffsetPage(0L, 10, true));
        final GenericRecord count = mock(GenericRecord.class);
        given(count.getValues()).willReturn(Map.of("count", 1L));
        final GenericRecord row = deltaRow();
        given(clickHouse.query(anyString(), any(QuerySettings.class))).willAnswer(invocation ->
                invocation.<String>getArgument(0).contains("count(") ? List.of(count) : List.of(row));

        final QueryResultPage page = rebuildingExecutor().execute(withComputed, query, 10, new QuerySettings().serverSetting("max_execution_time", "30"));

        final InOrder order = inOrder(clickHouse);
        order.verify(clickHouse).query(contains("count("), any(QuerySettings.class));
        order.verify(clickHouse).query(anyString(), anyMap(), any(QuerySettings.class));
        assertThat(page.totalCount()).isEqualTo(1L);
    }
}
