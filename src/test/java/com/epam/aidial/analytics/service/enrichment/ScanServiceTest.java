package com.epam.aidial.analytics.service.enrichment;

import com.epam.aidial.analytics.clickhouse.replication.ReplicaRouterStubs;
import com.epam.aidial.analytics.configuration.PipelineBudgetProperties;
import com.epam.aidial.analytics.configuration.QueryDslConfiguration;
import com.epam.aidial.analytics.configuration.ScanProperties;
import com.epam.aidial.analytics.exception.PipelineValidationException;
import com.epam.aidial.analytics.exception.SensitiveColumnNotEntitledException;
import com.epam.aidial.analytics.observability.TransitionLog;
import com.epam.aidial.analytics.service.enrichment.model.InputBinding;
import com.epam.aidial.analytics.service.enrichment.model.OutputBinding;
import com.epam.aidial.analytics.service.enrichment.model.ReadyWhen;
import com.epam.aidial.analytics.service.enrichment.model.ResolvedEnrichPipeline;
import com.epam.aidial.analytics.service.enrichment.model.TransformOutput;
import com.epam.aidial.analytics.service.enrichment.model.TransformType;
import com.epam.aidial.analytics.service.enrichment.model.TriggerKind;
import com.epam.aidial.analytics.service.enrichment.support.CursorCodec;
import com.epam.aidial.analytics.service.enrichment.support.CursorColumns;
import com.epam.aidial.analytics.service.enrichment.support.PipelineAuthorizer;
import com.epam.aidial.analytics.service.enrichment.support.ScanSourceMetadata;
import com.epam.aidial.analytics.service.enrichment.support.SensitiveProjectionGuard;
import com.epam.aidial.analytics.service.enrichment.validation.FilterSqlValidator;
import com.epam.aidial.analytics.service.pipeline.EnrichmentFreshness;
import com.epam.aidial.analytics.service.pipeline.PipelineEntity;
import com.epam.aidial.analytics.service.pipeline.PipelineService;
import com.epam.aidial.analytics.service.pipeline.SensitiveGuardStubs;
import com.epam.aidial.analytics.service.pipeline.model.EnrichSpec;
import com.epam.aidial.analytics.service.pipeline.preview.PreviewColumn;
import com.epam.aidial.analytics.service.pipeline.preview.PreviewColumnRole;
import com.epam.aidial.analytics.service.query.DialUsageLogTestModel;
import com.epam.aidial.analytics.service.query.model.ComparisonNode;
import com.epam.aidial.analytics.service.query.model.ComparisonOp;
import com.epam.aidial.analytics.service.query.model.FieldExpr;
import com.epam.aidial.analytics.service.query.model.FilterNode;
import com.epam.aidial.analytics.service.query.model.LogicalNode;
import com.epam.aidial.analytics.service.query.model.LogicalOp;
import com.epam.aidial.analytics.service.query.model.ValueExpr;
import com.epam.aidial.analytics.service.query.model.ValueType;
import com.epam.aidial.analytics.service.query.repository.StructuredQueryExecutor;
import com.epam.aidial.analytics.service.query.translate.ExprTranslator;
import com.epam.aidial.analytics.service.query.translate.FilterTranslator;
import com.epam.aidial.analytics.service.query.translate.ValueExprToObjectMapper;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import org.jooq.Record;
import org.jooq.SelectQuery;
import org.jooq.conf.ParamType;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.util.unit.DataSize;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * What the scan <b>issues</b>: the runner's page, pinned byte for byte, and the dry-run preview's reads that share
 * its plan — same joins, same clamp, a narrower select list and the opposite order.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ScanServiceTest {

    private static final String NAME = "tox-live";
    private static final String SOURCE = DialUsageLogTestModel.ENTITY;
    private static final String SESSION = DialUsageLogTestModel.ENRICHMENT_COLUMN;
    private static final String ENRICHMENT = "usage_client_identity";
    private static final String BODY = DialUsageLogTestModel.payload("request_body");

    @Mock
    private PipelineService pipelines;
    @Mock
    private PipelineAuthorizer authorizer;
    @Mock
    private ScanSourceMetadata scanSources;
    @Mock
    private SensitiveProjectionGuard sensitiveGuard;
    @Mock
    private FilterSqlValidator filterValidator;
    @Mock
    private FilterTranslator filterTranslator;
    @Mock
    private StructuredQueryExecutor executor;
    @Mock
    private CursorCodec codec;
    @Mock
    private EnrichmentFreshness freshness;
    @Mock
    private TableDefinitionRepository definitions;

    private ScanService service;

    @BeforeEach
    void setUp() {
        service = new ScanService(pipelines, authorizer, scanSources, sensitiveGuard, filterValidator, filterTranslator,
                new QueryDslConfiguration().clickhouseRenderContext(), executor, codec,
                new ScanProperties(Duration.ofSeconds(5), 100, 1000), freshness,
                new PipelineBudgetProperties(Duration.ofSeconds(30), DataSize.ofGigabytes(1)), new TransitionLog(),
                definitions, ReplicaRouterStubs.inPlace());
        given(scanSources.entityModel(SOURCE)).willReturn(DialUsageLogTestModel.modelWithEnrichment());
        given(scanSources.cursorColumns(SOURCE))
                .willReturn(new CursorColumns("_ingested_at", "event_id", SOURCE, null));
        // A filter naming an enrichment column no input binds: it must still draw the join.
        given(filterValidator.analyze(anyString(), any(), anyString(), anyBoolean())).willReturn(
                new FilterSqlValidator.FilterAnalysis(new ComparisonNode(ComparisonOp.NE, List.of()), Set.of(SESSION)));
        given(filterTranslator.toCondition(any(), any()))
                .willReturn(DSL.condition("\"usage_client_identity\".\"client_session_id\" != ''"));
        given(freshness.bound(any(), anyString())).willReturn(Optional.empty());
        given(executor.executeScan(any(), any(), any(), any())).willReturn(new ArrayList<>());
        SensitiveGuardStubs.givenEntitledCaller(sensitiveGuard);
    }

    /**
     * The runner's scan page, byte for byte as it rendered before the preview's reads were made to share its
     * plan. The preview is an operator's need; the scan's statement is the runner's contract, and the plan
     * extraction must not have moved it.
     */
    @Test
    void runnerScanRendersExactlyTheStatementItRenderedBeforeThePlanWasShared() {
        runnerScan(rowGrain("deployment"), null, null, null);

        assertThat(executed(1).getFirst()).isEqualTo(RUNNER_ROW_SCAN);
    }

    @Test
    void runnerGroupScanRendersExactlyTheStatementItRenderedBeforeThePlanWasShared() {
        runnerScan(group("deployment"), null, null, null);

        assertThat(executed(1).getFirst()).isEqualTo(RUNNER_GROUP_SCAN);
    }

    /**
     * The runner's page with every predicate source at once — a cursor, a {@code (from, to]} window and a partial
     * freshness clamp — on a partitioned source: one partition floor at the later lower bound, the seek, and the
     * clamp's {@code atMost}. Pinned so the preview's reuse of these helpers cannot move the runner's statement.
     */
    @Test
    void runnerScanWithCursorWindowAndPartialClampRendersExactlyItsStatement() {
        given(scanSources.cursorColumns(SOURCE)).willReturn(new CursorColumns("_ingested_at", "event_id", SOURCE, "request_time"));
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, 9_000L, "e9")));
        given(codec.decode("tok", SOURCE)).willReturn(new CursorCodec.Cursor(SOURCE, List.of("5000", "e5")));

        runnerScan(rowGrain("deployment"), "tok", Instant.ofEpochMilli(1_000L), Instant.ofEpochMilli(20_000L));

        assertThat(executed(1).getFirst()).isEqualTo(RUNNER_CURSOR_WINDOW_CLAMP_SCAN);
    }

    /**
     * An enrichment-sourced group key is projected under its qualified name and aliased to the plain grain key,
     * with a NULL or empty key excluded by the read.
     */
    @Test
    void runnerGroupScanOnAnEnrichmentSourcedKeyRendersExactlyItsStatement() {
        runnerScan(resolved(SESSION, "client_session_id", "deployment"), null, null, null);

        assertThat(executed(1).getFirst()).isEqualTo(RUNNER_ALIASED_GROUP_SCAN);
    }

    /**
     * A declaration stored before every write refused a computed group key is refused here too, before any statement:
     * the page would otherwise group by the stand-in tuple rendered in the field's place.
     */
    @Test
    void storedComputedGroupKeyIsRefusedBeforeAnyStatement() {
        given(pipelines.resolveForScan(NAME)).willReturn(
                resolved(DialUsageLogTestModel.payload("request_body_full"), "chat_id", "deployment"));
        given(scanSources.entityModel(SOURCE)).willReturn(DialUsageLogTestModel.withComputedFields(DialUsageLogTestModel.modelWithEnrichment()));

        assertThatThrownBy(() -> service.scan(NAME, null, 50, null, null))
                .isInstanceOf(PipelineValidationException.class)
                .hasMessageContaining("trigger.group_by references 'dial_usage_log_payload.request_body_full'");
        verify(executor, never()).executeScan(any(), any(), any(), any());
    }

    /** The refusal is by name, so a caller the entitlement gate would refuse gets the same 422, not the 403. */
    @Test
    void storedComputedGroupKeyIsRefusedByNameBeforeTheEntitlementGate() {
        given(pipelines.resolveForScan(NAME)).willReturn(
                resolved(DialUsageLogTestModel.payload("request_body_full"), "chat_id", "deployment"));
        given(scanSources.entityModel(SOURCE)).willReturn(DialUsageLogTestModel.withComputedFields(DialUsageLogTestModel.modelWithEnrichment()));
        willThrow(new SensitiveColumnNotEntitledException("not entitled")).given(sensitiveGuard).enforceEntity(any(), any(), any());

        assertThatThrownBy(() -> service.scan(NAME, null, 50, null, null))
                .isInstanceOf(PipelineValidationException.class)
                .hasMessageContaining("trigger.group_by references 'dial_usage_log_payload.request_body_full'");
        verify(sensitiveGuard, never()).enforceEntity(any(), any(), any());
    }

    /** {@code ready_when.signal} is projected as the computed verdict, not as the columns it reads. */
    @Test
    void runnerGroupScanWithReadySignalRendersExactlyItsStatement() {
        final ResolvedEnrichPipeline signalled = group("deployment");
        final ReadyWhen readyWhen = new ReadyWhen();
        readyWhen.setSignal("\"" + SESSION + "\" != ''");
        signalled.pipeline().setReadyWhen(readyWhen);

        runnerScan(signalled, null, null, null);

        assertThat(executed(1).getFirst()).isEqualTo(RUNNER_SIGNAL_GROUP_SCAN);
    }

    @Test
    void previewSampleCarriesOnlyTheGrainKeyAndTheInputsNewestFirst() {
        final ScanService.RowSample sample = service.previewRows(rowGrain("deployment"), 5, null, null, 0);

        final String sql = executed(1).getFirst();
        // The filter's enrichment column still draws its join and still filters; it is not returned.
        assertThat(sql).contains("left outer join \"usage_client_identity\"")
                .contains("where ((\"usage_client_identity\".\"client_session_id\" != '')");
        assertThat(sql).startsWith("select \"dial_usage_log\".\"event_id\" \"event_id\", "
                + "\"dial_usage_log\".\"deployment\" \"deployment\" from");
        assertThat(sql).doesNotContain("__cursor_v").doesNotContain("\"_ingested_at\" \"_ingested_at\"");
        assertThat(sql).endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") desc, toString(\"event_id\") desc limit 5");
        assertThat(sample.columns()).extracting(PreviewColumn::name, PreviewColumn::role).containsExactly(
                tuple("event_id", PreviewColumnRole.GRAIN_KEY),
                tuple("deployment", PreviewColumnRole.INPUT));
    }

    /**
     * Trial input's reads: the preview's narrow sample, carrying its cursor tuple, then a wide read of only the rows
     * returned, bounded above by the newest sampled row and selecting what a scan row carries — so a JSONata input
     * reading a filter or cursor column sees it as on the runner's page, and a heavy filter column is read for those
     * rows alone. The preview's rows are cut back to the sampled columns.
     */
    @Test
    void trialSampleReadsOnlyItsReturnedRowsScanShaped() {
        final Map<String, Object> sampled = new LinkedHashMap<>();
        sampled.put("event_id", "e2");
        sampled.put("deployment", "gpt-4");
        sampled.put("__cursor_v", 2_000L);
        sampled.put("__cursor_id", "e2");
        final Map<String, Object> older = new LinkedHashMap<>(sampled);
        older.put("event_id", "e1");
        older.put("__cursor_v", 1_000L);
        older.put("__cursor_id", "e1");
        final Map<String, Object> wide = new LinkedHashMap<>();
        wide.put("event_id", "e2");
        wide.put("deployment", "gpt-4");
        wide.put(SESSION, "s1");
        wide.put("_ingested_at", "2026-01-01T00:00:00Z");
        given(executor.executeScan(any(), any(), any(), any()))
                .willReturn(new ArrayList<>(List.of(sampled, older)))
                .willReturn(new ArrayList<>(List.of(wide)));

        final ScanService.RowSample sample = service.previewRows(rowGrain("deployment"), 5, null, null, 1);

        final List<String> statements = executed(2);
        assertThat(statements.getFirst()).startsWith("select \"dial_usage_log\".\"event_id\" \"event_id\", "
                + "\"dial_usage_log\".\"deployment\" \"deployment\", toUnixTimestamp64Milli(\"_ingested_at\") \"__cursor_v\"")
                .doesNotContain("\"_ingested_at\" \"_ingested_at\"")
                .endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") desc, toString(\"event_id\") desc limit 5");
        assertThat(statements.get(1)).startsWith("select \"dial_usage_log\".\"event_id\" \"event_id\", "
                + "\"dial_usage_log\".\"deployment\" \"deployment\", ")
                .contains("\"" + SESSION + "\"").contains("\"_ingested_at\" \"_ingested_at\"")
                .contains("<= (2000, 'e2')")
                .doesNotContain("__cursor_v")
                .endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") desc, toString(\"event_id\") desc limit 1");
        assertThat(sample.scanRows()).containsExactly(wide);
        assertThat(sample.rows()).hasSize(2)
                .allSatisfy(row -> assertThat(row).containsOnlyKeys("event_id", "deployment"));
    }

    /** No sampled row, no wide read. */
    @Test
    void emptyTrialSampleIssuesNoWideRead() {
        final ScanService.RowSample sample = service.previewRows(rowGrain("deployment"), 5, null, null, 3);

        executed(1);
        assertThat(sample.scanRows()).isEmpty();
    }

    @Test
    void enrichmentWithNoBoundWithholdsThePreviewWithoutStatement() {
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, null, null)));

        final ScanService.RowSample sample = service.previewRows(rowGrain("deployment"), 5, null, null, 0);

        assertThat(sample.heldBy()).isEqualTo(ENRICHMENT);
        assertThat(sample.rows()).isEmpty();
        assertThat(sample.columns()).isNotEmpty();
        verify(executor, times(0)).executeScan(any(), any(), any(), any());
    }

    @Test
    void partialClampIsProbedPastTheBoundForTheNewestVersionAlone() {
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, 1_000L, "e1")));
        given(executor.executeScan(any(), any(), any(), any()))
                .willReturn(new ArrayList<>())
                .willReturn(new ArrayList<>(List.of(Map.of("__cursor_v", 9_000L))));

        final ScanService.RowSample sample = service.previewRows(rowGrain("deployment"), 5, null, null, 0);

        final List<String> statements = executed(2);
        assertThat(statements.getFirst()).contains("<= (1000, 'e1')");
        assertThat(statements.get(1)).startsWith("select toUnixTimestamp64Milli(\"_ingested_at\") \"__cursor_v\" from")
                .contains("> (1000, 'e1')")
                .endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") desc limit 1");
        assertThat(sample.aboveBound()).isEqualTo(9_000L);
    }

    /**
     * With a {@code from} as well as the bound, the probe renders one partition floor, at the later of the two —
     * the window and the seek share it, as they do on the runner's page.
     */
    @Test
    void clampProbeWithWindowRendersOnePartitionFloorAtTheLaterBound() {
        given(scanSources.cursorColumns(SOURCE)).willReturn(new CursorColumns("_ingested_at", "event_id", SOURCE, "request_time"));
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, 9_000L, "e9")));

        service.previewRows(rowGrain("deployment"), 5, Instant.ofEpochMilli(1_000L), null, 0);

        final String probe = executed(2).get(1);
        assertThat(probe).contains("> (9000, 'e9')").contains("\"_ingested_at\" > fromUnixTimestamp64Milli(1000)");
        assertThat(probe.split("min\\(", -1)).hasSize(2);
        assertThat(probe).contains("where \"_ingested_at\" >= fromUnixTimestamp64Milli(9000) settings final=0)");
    }

    /** A named group asks the plan alone whether an enrichment withholds everything: no statement is issued. */
    @Test
    void withholdingEnrichmentIsAnsweredWithoutStatement() {
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, null, null)));

        assertThat(service.withholdingEnrichment(group("deployment"))).isEqualTo(ENRICHMENT);
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, 9_000L, "e9")));
        assertThat(service.withholdingEnrichment(group("deployment"))).isNull();
        verify(executor, times(0)).executeScan(any(), any(), any(), any());
    }

    @Test
    void theGroupChoiceSkipsAnEmptyKeyAndLooksAtTheLastDayFirst() {
        given(executor.executeScan(any(), any(), any(), any()))
                .willReturn(new ArrayList<>())
                .willReturn(new ArrayList<>(List.of(Map.of("__group_key", "chat-9"))));

        final ScanService.GroupPick pick = service.pickGroup(group("deployment"));

        final List<String> statements = executed(2);
        assertThat(statements.getFirst())
                .startsWith("select toString(\"dial_usage_log\".\"chat_id\") \"__group_key\" from")
                .contains("\"dial_usage_log\".\"chat_id\" is not null")
                .contains("toString(\"dial_usage_log\".\"chat_id\") != ''")
                .contains("\"_ingested_at\" > fromUnixTimestamp64Milli(")
                .endsWith("limit 1");
        assertThat(statements.get(1)).doesNotContain("fromUnixTimestamp64Milli(");
        assertThat(pick.groupKey()).isEqualTo("chat-9");
        assertThat(pick.columns()).extracting(PreviewColumn::name).containsExactly("deployment");
    }

    @Test
    void groupChoiceHeldByAnEnrichmentReadsNothing() {
        given(freshness.bound(any(), anyString())).willReturn(Optional.of(new EnrichmentFreshness.Bound(ENRICHMENT, null, null)));

        final ScanService.GroupPick pick = service.pickGroup(group("deployment"));

        assertThat(pick.heldBy()).isEqualTo(ENRICHMENT);
        assertThat(pick.groupKey()).isNull();
        verify(executor, times(0)).executeScan(any(), any(), any(), any());
    }

    /**
     * A filter that names source columns only, over a pipeline binding an enrichment column it does not filter on: the
     * enrichment is read through its binding alone, so it is joined for the page's keys, and the page selection carries
     * the whole filter beside the cursor predicates.
     */
    @Test
    void wholeSourceOnlyFilterBoundsThePageSelection() {
        final String sql = keyedScan(and(since(), notEcho()), Set.of("request_time", "deployment"), "deployment", SESSION);

        final List<String> keys = pageKeySubqueries(sql);
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).startsWith("(select \"__adas_scan_key\" from (select \"dial_usage_log\".\"event_id\" "
                        + "\"__adas_scan_key\" from \"dial_usage_log\" where (")
                .contains("where (\"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000) and "
                        + "\"dial_usage_log\".\"deployment\" <> 'echo' and (\"_ingested_at\" <= now64(3) - toIntervalMillisecond(5000)))");
        assertThat(sql).contains("left outer join \"usage_client_identity\" on ((\"dial_usage_log\".\"event_id\" = "
                + "\"usage_client_identity\".\"event_id\") and (\"usage_client_identity\".\"event_id\" IN " + keys.getFirst() + "))");
    }

    /**
     * A filter that names source columns only keys the joins a read does not defer on itself whole, beside the cursor
     * predicates: here a group pipeline's key, which its page projects and which is never deferred.
     */
    @Test
    void wholeSourceOnlyFilterKeysTheJoinsOnItselfWhole() {
        keyedService(and(since(), notEcho()), Set.of("request_time", "deployment"));
        runnerScan(resolved(SESSION, "chat_id"), null, null, null);

        assertThat(keySubSelect(executed(1).getFirst())).isEqualTo("where ((\"_ingested_at\" <= now64(3) - "
                + "toIntervalMillisecond(5000)) and \"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000) and "
                + "\"dial_usage_log\".\"deployment\" <> 'echo')");
    }

    /**
     * A bound enrichment on other keys than the deferred body is joined keyed, as before, in the read only: the page
     * selection joins what its filter reads, and a join only the projection reads cannot drop a row.
     */
    @Test
    void pageSelectionSkipsJoinsOnlyTheProjectionReads() {
        final String sql = pageKeyedScan(and(since(), notEcho()), Set.of("request_time", "deployment"), rowGrain(BODY, SESSION));

        final List<String> keys = pageKeySubqueries(sql);
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).doesNotContain("usage_client_identity").doesNotContain("dial_usage_log_payload");
        assertThat(keySubSelect(sql)).contains("\"dial_usage_log\".\"deployment\" <> 'echo'");
        assertThat(sql).contains("left outer join \"dial_usage_log_payload\" on");
    }

    /**
     * A first scan (no cursor) under a filter mixing a source-column time bound with an enrichment-column condition:
     * the time bound, and only the source conjuncts, key the enrichment join, so the join no longer spans the
     * source's whole history. The outer WHERE still carries the whole filter.
     */
    @Test
    void mixedFilterKeysTheJoinsOnItsSourceOnlyConjunctsAlone() {
        final String sql = keyedScan(and(since(), sessionSet(), notEcho()),
                Set.of("request_time", "deployment", SESSION), "deployment");

        assertThat(keySubSelect(sql)).isEqualTo("where ((\"_ingested_at\" <= now64(3) - toIntervalMillisecond(5000)) and "
                + "\"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000) and "
                + "\"dial_usage_log\".\"deployment\" <> 'echo')");
        assertThat(sql).contains(") \"usage_client_identity\" on (\"dial_usage_log\".\"event_id\" = \"usage_client_identity\".\"event_id\") "
                + "where (\"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000) and "
                + "\"usage_client_identity\".\"client_session_id\" <> '' and \"dial_usage_log\".\"deployment\" <> 'echo' and ");
    }

    /** A filter whose only conjuncts read enrichments adds nothing: the join is keyed on the cursor predicates alone. */
    @Test
    void enrichmentOnlyFilterAddsNothingToTheJoinKeys() {
        final String sql = keyedScan(sessionSet(), Set.of(SESSION), "deployment");

        assertThat(keySubSelect(sql)).isEqualTo("where (\"_ingested_at\" <= now64(3) - toIntervalMillisecond(5000))");
    }

    /** The preview's sample shares the scan's plan, so an unwindowed preview is keyed on the same conjuncts. */
    @Test
    void unwindowedPreviewKeysTheJoinsOnTheSourceOnlyConjuncts() {
        keyedService(and(since(), sessionSet()), Set.of("request_time", SESSION));

        service.previewRows(rowGrain("deployment"), 5, null, null, 0);

        assertThat(keySubSelect(executed(1).getFirst())).isEqualTo("where ((\"_ingested_at\" <= now64(3) - "
                + "toIntervalMillisecond(5000)) and \"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000))");
    }

    /**
     * A first scan binding a body under a filter that reads {@code usage_client_identity}: the payload is joined as its
     * bare table for the page's keys, the outer WHERE keeps the page's keys, and the page selection — the same K text
     * in both places — carries the whole filter with its own identity join, the scan's order and its limit, and reads
     * no payload column.
     */
    @Test
    void firstScanJoinsBoundBodyForThePageKeysOnly() {
        final String sql = pageKeyedScan(and(since(), sessionSet()), Set.of("request_time", SESSION), rowGrain(BODY));

        final List<String> keys = pageKeySubqueries(sql);
        assertThat(keys).hasSize(2);
        assertThat(keys.get(1)).isEqualTo(keys.get(0));
        final String k = keys.getFirst();
        assertThat(sql).contains("left outer join \"dial_usage_log_payload\" on ((\"dial_usage_log\".\"event_id\" = "
                + "\"dial_usage_log_payload\".\"event_id\") and (\"dial_usage_log\".\"request_time\" = "
                + "\"dial_usage_log_payload\".\"request_time\") and ((\"dial_usage_log_payload\".\"event_id\", "
                + "\"dial_usage_log_payload\".\"request_time\") IN " + k + "))");
        assertThat(sql).contains("((\"dial_usage_log\".\"event_id\", \"dial_usage_log\".\"request_time\") IN " + k
                + ") or \"dial_usage_log\".\"event_id\" is null or \"dial_usage_log\".\"request_time\" is null)) "
                + "order by toUnixTimestamp64Milli(\"_ingested_at\") asc, toString(\"event_id\") asc limit 50");
        assertThat(k).startsWith("(select \"__adas_scan_key\", \"__adas_scan_part\" from (select \"dial_usage_log\".\"event_id\" "
                + "\"__adas_scan_key\", \"dial_usage_log\".\"request_time\" \"__adas_scan_part\" from \"dial_usage_log\" left outer join (")
                .doesNotContain("dial_usage_log_payload")
                .contains("where (\"dial_usage_log\".\"request_time\" >= fromUnixTimestamp64Milli(946684800000) and "
                        + "\"usage_client_identity\".\"client_session_id\" <> '' and ")
                .endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") asc, toString(\"event_id\") asc limit 50) "
                        + "\"__adas_scan_page\")");
    }

    /** The preview sample takes the same shape, newest first, with the preview's own limit. */
    @Test
    void unwindowedPreviewJoinsBoundBodyForItsPageKeysOnly() {
        pageKeyedService(and(since(), sessionSet()), Set.of("request_time", SESSION));

        service.previewRows(rowGrain(BODY), 5, null, null, 0);

        final List<String> keys = pageKeySubqueries(executed(1).getFirst());
        assertThat(keys).hasSize(2);
        assertThat(keys.getFirst()).doesNotContain("dial_usage_log_payload")
                .endsWith("order by toUnixTimestamp64Milli(\"_ingested_at\") desc, toString(\"event_id\") desc limit 5) "
                        + "\"__adas_scan_page\")");
    }

    /** The trial-input read is page-keyed too, on its own limit. */
    @Test
    void trialInputReadJoinsBoundBodyForItsPageKeysOnly() {
        pageKeyedService(and(since(), sessionSet()), Set.of("request_time", SESSION));
        final Map<String, Object> sampled = new LinkedHashMap<>();
        sampled.put("event_id", "e1");
        sampled.put(BODY, "{}");
        sampled.put("__cursor_v", 1000L);
        sampled.put("__cursor_id", "e1");
        given(executor.executeScan(any(), any(), any(), any())).willReturn(new ArrayList<>(List.of(sampled)));

        service.previewRows(rowGrain(BODY), 5, null, null, 1);

        final List<String> statements = executed(2);
        assertThat(pageKeySubqueries(statements.get(1))).hasSize(2);
        assertThat(pageKeySubqueries(statements.get(1)).getFirst()).endsWith("desc limit 1) \"__adas_scan_page\")");
    }

    /** A filter reading the payload needs the payload to choose the page, so nothing is deferred. */
    @Test
    void enrichmentTheFilterReadsIsNotDeferred() {
        final String sql = pageKeyedScan(and(since(), sessionSet()), Set.of("request_time", SESSION,
                DialUsageLogTestModel.payload("request_tags")), rowGrain(BODY));

        assertThat(sql).doesNotContain("__adas_scan_key");
    }

    /** A group pipeline's page projects no bound input, so it defers nothing. */
    @Test
    void groupScanIsNotPageKeyed() {
        final String sql = pageKeyedScan(and(since(), sessionSet()), Set.of("request_time", SESSION), group(BODY));

        assertThat(sql).doesNotContain("__adas_scan_key");
    }

    private String pageKeyedScan(FilterNode filter, Set<String> columns, ResolvedEnrichPipeline resolved) {
        pageKeyedService(filter, columns);
        runnerScan(resolved, null, null, null);
        return executed(1).getFirst();
    }

    /** The keyed service over a model whose payload is keyed and aligned, as the catalog joins it. */
    private void pageKeyedService(FilterNode filter, Set<String> columns) {
        keyedService(filter, columns);
        given(scanSources.entityModel(SOURCE)).willReturn(DialUsageLogTestModel.modelWithAlignedPayloadAndKeyedEnrichment());
    }

    /** Every page-key subquery {@code (select "__adas_scan_key" ...)} in {@code sql}, parentheses included, in order. */
    private static List<String> pageKeySubqueries(String sql) {
        final String marker = "(select \"__adas_scan_key\"";
        final List<String> found = new ArrayList<>();
        int from = sql.indexOf(marker);
        while (from >= 0) {
            int depth = 0;
            int end = from;
            for (int i = from; i < sql.length(); i++) {
                final char c = sql.charAt(i);
                if (c == '(') {
                    depth++;
                } else if (c == ')' && --depth == 0) {
                    end = i + 1;
                    break;
                }
            }
            found.add(sql.substring(from, end));
            from = sql.indexOf(marker, end);
        }
        return found;
    }

    /** A first scan, with no cursor, of a row-grain pipeline binding {@code inputs} over the keyed enrichment model. */
    private String keyedScan(FilterNode filter, Set<String> columns, String... inputs) {
        keyedService(filter, columns);
        runnerScan(rowGrain(inputs), null, null, null);
        return executed(1).getFirst();
    }

    /** The service over the keyed enrichment model, translating {@code filter} for real. */
    private void keyedService(FilterNode filter, Set<String> columns) {
        final FilterTranslator real = new FilterTranslator(new ExprTranslator(new ValueExprToObjectMapper()));
        service = new ScanService(pipelines, authorizer, scanSources, sensitiveGuard, filterValidator, real,
                new QueryDslConfiguration().clickhouseRenderContext(), executor, codec,
                new ScanProperties(Duration.ofSeconds(5), 100, 1000), freshness,
                new PipelineBudgetProperties(Duration.ofSeconds(30), DataSize.ofGigabytes(1)), new TransitionLog(),
                definitions, ReplicaRouterStubs.inPlace());
        given(scanSources.entityModel(SOURCE)).willReturn(DialUsageLogTestModel.modelWithKeyedEnrichment());
        given(filterValidator.analyze(anyString(), any(), anyString(), anyBoolean()))
                .willReturn(new FilterSqlValidator.FilterAnalysis(filter, columns));
    }

    /** The WHERE of the enrichment join's key sub-select, up to the sub-select's closing parenthesis. */
    private static String keySubSelect(String sql) {
        final String marker = "\"event_id\" IN (select \"dial_usage_log\".\"event_id\" from \"dial_usage_log\" ";
        final int start = sql.indexOf(marker);
        assertThat(start).as("a keyed join in %s", sql).isNotNegative();
        final String rest = sql.substring(start + marker.length());
        int depth = 0;
        for (int i = 0; i < rest.length(); i++) {
            final char c = rest.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                if (depth == 0) {
                    return rest.substring(0, i);
                }
                depth--;
            }
        }
        return rest;
    }

    private static FilterNode and(FilterNode... args) {
        return new LogicalNode(LogicalOp.AND, List.of(args));
    }

    private static FilterNode since() {
        return new ComparisonNode(ComparisonOp.GE,
                List.of(new FieldExpr("request_time"), new ValueExpr(ValueType.TIMESTAMP, "946684800000")));
    }

    private static FilterNode notEcho() {
        return new ComparisonNode(ComparisonOp.NE, List.of(new FieldExpr("deployment"), new ValueExpr(ValueType.STRING, "echo")));
    }

    private static FilterNode sessionSet() {
        return new ComparisonNode(ComparisonOp.NE, List.of(new FieldExpr(SESSION), new ValueExpr(ValueType.STRING, "")));
    }

    private List<String> executed(int expected) {
        final ArgumentCaptor<SelectQuery<Record>> captor = ArgumentCaptor.captor();
        verify(executor, times(expected)).executeScan(captor.capture(), any(), any(), any());
        return captor.getAllValues().stream().map(select -> select.getSQL(ParamType.INLINED)).toList();
    }

    /** The runner's scan of {@code resolved}, through its own entry point, with a 50-row page. */
    private void runnerScan(ResolvedEnrichPipeline resolved, String cursor, Instant from, Instant to) {
        given(pipelines.resolveForScan(NAME)).willReturn(resolved);
        service.scan(NAME, cursor, 50, from, to);
    }

    private static ResolvedEnrichPipeline rowGrain(String... columns) {
        return resolved(null, "event_id", columns);
    }

    private static ResolvedEnrichPipeline group(String... columns) {
        return resolved("chat_id", "chat_id", columns);
    }

    /**
     * An {@code llm} pipeline on {@link #SOURCE}, row-grain or grouped by {@code groupBy}, binding {@code columns},
     * whose target is keyed on {@code grainKey}.
     */
    private static ResolvedEnrichPipeline resolved(String groupBy, String grainKey, String... columns) {
        final PipelineEntity pipeline = new PipelineEntity();
        pipeline.setName(NAME);
        pipeline.setTarget("tox_label");
        pipeline.setInputTable(SOURCE);
        pipeline.setFilterSql("\"" + SESSION + "\" != ''");
        if (groupBy != null) {
            pipeline.setTriggerKind(TriggerKind.GROUP);
            pipeline.setTriggerGroupBy(groupBy);
        } else {
            pipeline.setTriggerKind(TriggerKind.SCHEDULE);
            pipeline.setTriggerCron("0 * * * * *");
        }
        final EnrichSpec spec = new EnrichSpec();
        final List<InputBinding> bindings = new ArrayList<>();
        for (final String column : columns) {
            final InputBinding binding = new InputBinding();
            binding.setVar("v_" + column);
            binding.setColumn(column);
            bindings.add(binding);
        }
        spec.setInputBindings(bindings);
        final TransformOutput output = new TransformOutput();
        output.setName("label");
        spec.getTransform().setType(TransformType.LLM);
        spec.getTransform().setOutputs(List.of(output));
        final OutputBinding outputBinding = new OutputBinding();
        outputBinding.setVar("label");
        outputBinding.setColumn("label");
        spec.setOutputBindings(List.of(outputBinding));
        return new ResolvedEnrichPipeline(pipeline, spec, SOURCE, grainKey, "_ingested_at");
    }

    /** The runner's row-grain page as rendered before the plan extraction, captured from that revision. */
    private static final String RUNNER_ROW_SCAN = "select \"usage_client_identity\".\"client_session_id\" \"usage_client_identity.client_session_id\", "
            + "\"dial_usage_log\".\"deployment\" \"deployment\", \"dial_usage_log\".\"event_id\" \"event_id\", "
            + "\"dial_usage_log\".\"_ingested_at\" \"_ingested_at\", toUnixTimestamp64Milli(\"_ingested_at\") "
            + "\"__cursor_v\", toString(\"event_id\") \"__cursor_id\" from \"dial_usage_log\" left outer join "
            + "\"usage_client_identity\" on \"dial_usage_log\".\"event_id\" = \"usage_client_identity\".\"event_id\" "
            + "where ((\"usage_client_identity\".\"client_session_id\" != '') and (\"_ingested_at\" <= now64(3) - "
            + "toIntervalMillisecond(5000))) order by toUnixTimestamp64Milli(\"_ingested_at\") asc, "
            + "toString(\"event_id\") asc limit 50";

    /** The runner's group dirty-mark page as rendered before the plan extraction, captured from that revision. */
    private static final String RUNNER_GROUP_SCAN = "select \"usage_client_identity\".\"client_session_id\" \"usage_client_identity.client_session_id\", "
            + "\"dial_usage_log\".\"chat_id\" \"chat_id\", \"dial_usage_log\".\"_ingested_at\" \"_ingested_at\", "
            + "\"dial_usage_log\".\"event_id\" \"event_id\", toUnixTimestamp64Milli(\"_ingested_at\") \"__cursor_v\", "
            + "toString(\"event_id\") \"__cursor_id\" from \"dial_usage_log\" left outer join "
            + "\"usage_client_identity\" on \"dial_usage_log\".\"event_id\" = \"usage_client_identity\".\"event_id\" "
            + "where ((\"usage_client_identity\".\"client_session_id\" != '') and (\"_ingested_at\" <= now64(3) - "
            + "toIntervalMillisecond(5000))) order by toUnixTimestamp64Milli(\"_ingested_at\") asc, "
            + "toString(\"event_id\") asc limit 50";

    /** The runner's row-grain page past a cursor, inside a window and under a partial clamp, as rendered on this revision. */
    private static final String RUNNER_CURSOR_WINDOW_CLAMP_SCAN = "select \"usage_client_identity\".\"client_session_id\" \"usage_client_identity.client_session_id\", "
            + "\"dial_usage_log\".\"deployment\" \"deployment\", \"dial_usage_log\".\"event_id\" \"event_id\", "
            + "\"dial_usage_log\".\"_ingested_at\" \"_ingested_at\", toUnixTimestamp64Milli(\"_ingested_at\") "
            + "\"__cursor_v\", toString(\"event_id\") \"__cursor_id\" from \"dial_usage_log\" left outer join "
            + "\"usage_client_identity\" on \"dial_usage_log\".\"event_id\" = \"usage_client_identity\".\"event_id\" "
            + "where ((\"usage_client_identity\".\"client_session_id\" != '') and (\"_ingested_at\" <= now64(3) - "
            + "toIntervalMillisecond(5000)) and (\"_ingested_at\" > fromUnixTimestamp64Milli(1000)) and "
            + "(\"_ingested_at\" <= fromUnixTimestamp64Milli(20000)) and "
            + "((toUnixTimestamp64Milli(\"_ingested_at\"), toString(\"event_id\")) > (5000, 'e5')) and "
            + "(\"dial_usage_log\".\"request_time\" >= (select min(\"request_time\") from \"dial_usage_log\" where "
            + "\"_ingested_at\" >= fromUnixTimestamp64Milli(5000) settings final=0)) and "
            + "((toUnixTimestamp64Milli(\"_ingested_at\"), toString(\"event_id\")) <= (9000, 'e9'))) order by "
            + "toUnixTimestamp64Milli(\"_ingested_at\") asc, toString(\"event_id\") asc limit 50";

    /** The runner's dirty-mark page over an enrichment-sourced group key, as rendered on this revision. */
    private static final String RUNNER_ALIASED_GROUP_SCAN = "select \"usage_client_identity\".\"client_session_id\" \"usage_client_identity.client_session_id\", "
            + "\"dial_usage_log\".\"_ingested_at\" \"_ingested_at\", \"dial_usage_log\".\"event_id\" \"event_id\", "
            + "\"usage_client_identity\".\"client_session_id\" \"client_session_id\", "
            + "toUnixTimestamp64Milli(\"_ingested_at\") \"__cursor_v\", toString(\"event_id\") \"__cursor_id\" from "
            + "\"dial_usage_log\" left outer join \"usage_client_identity\" on \"dial_usage_log\".\"event_id\" = "
            + "\"usage_client_identity\".\"event_id\" where (\"usage_client_identity\".\"client_session_id\" is not "
            + "null and (toString(\"usage_client_identity\".\"client_session_id\") != '') and "
            + "(\"usage_client_identity\".\"client_session_id\" != '') and (\"_ingested_at\" <= now64(3) - "
            + "toIntervalMillisecond(5000))) order by toUnixTimestamp64Milli(\"_ingested_at\") asc, "
            + "toString(\"event_id\") asc limit 50";

    /** The runner's dirty-mark page carrying the ready_when.signal verdict, as rendered on this revision. */
    private static final String RUNNER_SIGNAL_GROUP_SCAN = "select \"usage_client_identity\".\"client_session_id\" \"usage_client_identity.client_session_id\", "
            + "\"dial_usage_log\".\"chat_id\" \"chat_id\", \"dial_usage_log\".\"_ingested_at\" \"_ingested_at\", "
            + "\"dial_usage_log\".\"event_id\" \"event_id\", toUnixTimestamp64Milli(\"_ingested_at\") \"__cursor_v\", "
            + "toString(\"event_id\") \"__cursor_id\", (\"usage_client_identity\".\"client_session_id\" != '') "
            + "\"__signal\" from \"dial_usage_log\" left outer join \"usage_client_identity\" on "
            + "\"dial_usage_log\".\"event_id\" = \"usage_client_identity\".\"event_id\" where "
            + "((\"usage_client_identity\".\"client_session_id\" != '') and (\"_ingested_at\" <= now64(3) - "
            + "toIntervalMillisecond(5000))) order by toUnixTimestamp64Milli(\"_ingested_at\") asc, "
            + "toString(\"event_id\") asc limit 50";
}
