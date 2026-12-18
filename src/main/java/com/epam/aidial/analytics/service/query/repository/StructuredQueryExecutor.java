package com.epam.aidial.analytics.service.query.repository;

import com.clickhouse.client.api.data_formats.internal.BinaryStreamReader;
import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.ClickHouseBudget;
import com.epam.aidial.analytics.clickhouse.ClickHouseClientWrapper;
import com.epam.aidial.analytics.clickhouse.FinalSettings;
import com.epam.aidial.analytics.clickhouse.JsonDocuments;
import com.epam.aidial.analytics.clickhouse.StatementTag;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaRouter;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaScope;
import com.epam.aidial.analytics.configuration.QueryStreamProperties;
import com.epam.aidial.analytics.exception.QueryValidationException;
import com.epam.aidial.analytics.observability.SqlLog;
import com.epam.aidial.analytics.observability.trace.LogExecution;
import com.epam.aidial.analytics.service.query.ComputedField;
import com.epam.aidial.analytics.service.query.QueryEntityModel;
import com.epam.aidial.analytics.service.query.model.OffsetPage;
import com.epam.aidial.analytics.service.query.model.QueryMode;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.rebuild.ComputedFieldCompleter;
import com.epam.aidial.analytics.service.query.translate.StructuredQueryBuilder;
import com.epam.aidial.analytics.service.security.RowPolicyFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.SelectQuery;
import org.jooq.conf.ParamType;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Entity-agnostic execution engine. It validates the request, builds the jOOQ query model via
 * {@link StructuredQueryBuilder} on the connection-less CLICKHOUSE render context (joining only the
 * enrichments a query references), renders it to a self-contained SQL string (parameters inlined),
 * and runs it through the {@link ClickHouseClientWrapper}. Rows come back as ordered field-name →
 * value maps; a total count is computed (via a separate rendered {@code count(*)}) only for row-mode
 * offset paging with {@code include_total}.
 *
 * <p>jOOQ is render-only here — it never opens a connection. Execution is entirely the ClickHouse HTTP
 * client's job.
 *
 * <p>Two kinds of read pass through here, and they deduplicate differently (see {@link FinalSettings}).
 * A <b>user read</b> — {@link #execute} (the row query and its {@code count(*)} total) and
 * {@link #executeComposite} — carries no {@code final} setting: the builder has already rendered
 * {@code FINAL} on every table the query reads final (see {@code FinalDecision}), and nothing on one it
 * reads raw. A <b>pipeline read</b> — every {@code executeScan} overload — runs under {@code final = 1},
 * so its reads return the deduplicated, latest-version-wins view of {@code ReplacingMergeTree} data whatever
 * any flag says; the setting is a no-op on engines that do not support {@code FINAL}. Either kind carries
 * {@code do_not_merge_across_partitions_select_final = 1} when what it reads final is partition-local
 * ({@link QueryEntityModel#partitionLocal()}), so ClickHouse deduplicates inside each partition and keeps
 * pruning partitions under {@code FINAL} — the difference between a one-row heavy-column lookup reading
 * 4 MB and reading every part of the table. An entry point handed no model runs cross-partition, which is
 * never wrong.
 *
 * <p><b>Row policies ride on user reads only, and last.</b> The two user-read entry points hand their merged
 * settings to {@link RowPolicyFilter#apply} as the final step, so the caller's {@code additional_table_filters}
 * cannot be replaced by anything merged before it, and the {@code count(*)} total — run under a copy of the
 * same settings — is filtered exactly as its page is. The pipeline overloads never carry it: they read under
 * pipeline settings, and the paths that reach them refuse a row-confined caller instead.
 *
 * <p><b>Which replica.</b> A user query ({@link #execute}, {@link #executeComposite}) executes on one replica the
 * {@link ReplicaRouter} chooses per request, its count statement included, and is re-run once on the primary when
 * that replica cannot be reached or has not applied a recent DDL yet. The settings are identical on every replica,
 * row-policy filters included. The scan overloads are pipeline reads: they execute on the replica their pipeline run
 * bound. See {@code openspec/specs/clickhouse-replication/spec.md}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@LogExecution
public class StructuredQueryExecutor {

    private final StructuredQueryBuilder queryBuilder;
    private final DSLContext renderContext;
    private final ClickHouseClientWrapper clickHouse;
    private final RowPolicyFilter rowPolicies;
    private final ReplicaRouter replicas;

    /** Completes the computed fields a statement projects. */
    private final ComputedFieldCompleter completer;

    /** How a streamed read sizes its groups ({@code query.stream.*}; see {@link Group}). */
    private final QueryStreamProperties streamGroups;

    /** What a rebuild statement's id is minted from on the query surfaces: {@code adas-query-rebuild-{uuid}}. */
    static final StatementTag QUERY_REBUILD = new StatementTag("query", "rebuild");

    /** As {@link #QUERY_REBUILD} for a pipeline read that carries no tag of its own: {@code adas-pipeline-rebuild-{uuid}}. */
    static final StatementTag PIPELINE_REBUILD = new StatementTag("pipeline", "rebuild");

    /** What a streamed statement's id is minted from — {@code adas-query-stream-{uuid}} — so it can be killed by it. */
    static final StatementTag QUERY_STREAM = new StatementTag("query", "stream");

    /**
     * Translates and runs {@code query} against the resolved {@code model}.
     *
     * @throws QueryValidationException if the query is null, targets a different entity, or uses an
     *     unsupported field/function/feature
     */
    public QueryResultPage execute(QueryEntityModel model, StructuredQuery query) {
        return execute(model, query, StructuredQueryBuilder.MAX_LIMIT, new QuerySettings());
    }

    /**
     * As {@link #execute(QueryEntityModel, StructuredQuery)} but with {@code maxLimit} as the caller's own
     * row ceiling in place of the shared {@link StructuredQueryBuilder#MAX_LIMIT}, and with caller-supplied
     * settings <em>merged over</em> the user-read {@link FinalSettings}. Both executed statements (the row query and the {@code count(*)} total) carry them,
     * since a caller pays for both; a wall-clock ceiling among them is shared across the two rather than
     * granted twice (see {@link ClickHouseBudget#remainingTime}).
     *
     * <p>Opt-in per call site by design. The one caller today is {@code StructuredQueryService}, which
     * passes the Flight transport's own {@code flight.max-rows} where it applies and attaches the
     * {@code query.budget.*} resource ceilings, because the cost of a caller-supplied query is bounded by
     * nothing the caller supplies. The enrichment scan, group-fetch, materialize and aggregate-refresh
     * callers attach {@code pipeline.budget.*} to the
     * {@link #executeScan(SelectQuery, QuerySettings, QueryEntityModel)} overload for the same reason: their
     * own row limits bound what they return, not what they read.
     */
    public QueryResultPage execute(
            QueryEntityModel model, StructuredQuery query, int maxLimit, QuerySettings extra) {
        if (query == null) {
            throw new QueryValidationException("query must not be null");
        }
        if (!model.entity().equals(query.entity())) {
            throw new QueryValidationException("the " + model.entity() + " query model only supports entity '"
                    + model.entity() + "', got '" + query.entity() + "'");
        }

        // readsFinal() may throw IllegalFinalException; build() validates fields/functions/features and may
        // throw QueryValidationException.
        final boolean partitionLocal = model.partitionLocal() && queryBuilder.readsFinal(model, query);
        final QuerySettings settings = rowPolicies.apply(FinalSettings.mergedOver(FinalSettings.userRead(partitionLocal), extra));
        final SelectQuery<Record> select = queryBuilder.build(renderContext, model, query, maxLimit);
        final String sql = render(select);
        SqlLog.LOG.debug("Executing structured {} query: {}", model.entity(), sql);
        // One replica for the row, count and rebuild statements; all are read to the end before anything is returned,
        // so a re-run on the primary never follows a row already handed to the caller.
        return replicas.queryWithin(spent -> {
            // A re-run on the primary inherits what the failed attempt left of the request's ceiling.
            final long startedAt = System.nanoTime() - spent.toNanos();
            final List<Map<String, Object>> rows = materialize(sql, select, forAttempt(settings, spent));
            final Long totalCount = totalCount(model, query, settings, startedAt);
            // After the total, not before: the count is part of the read the caller asked for and fails it when it times
            // out, while a rebuild short of time only degrades its rows to partial — so the count gets the budget first.
            complete(select, rows, settings, startedAt, ComputedFieldCompleter.Surface.QUERY, null);
            log.debug("Structured {} query returned {} row(s), totalCount={}", model.entity(), rows.size(), totalCount);
            return new QueryResultPage(outputColumns(select), rows, totalCount);
        });
    }

    /**
     * Runs everything {@link #execute(QueryEntityModel, StructuredQuery, int, QuerySettings)} does up to —
     * and excluding — the ClickHouse round trip: the entity-coherence check and the full
     * {@link StructuredQueryBuilder} pass (field allowlist, function catalog, mode coherence, window
     * placement, limit governance). The built jOOQ model is deliberately discarded, so a query this method
     * accepts is one execution would not reject, and ClickHouse is never contacted.
     *
     * <p>Kept beside {@code execute} rather than in the caller so the two cannot drift: a governance rule
     * added to the builder is picked up by both, and there is no second copy of the pre-flight sequence.
     *
     * @throws QueryValidationException if the query is null, targets a different entity, or uses an
     *     unsupported field/function/feature
     */
    public void validate(QueryEntityModel model, StructuredQuery query, int maxLimit) {
        if (query == null) {
            throw new QueryValidationException("query must not be null");
        }
        if (!model.entity().equals(query.entity())) {
            throw new QueryValidationException("the " + model.entity() + " query model only supports entity '"
                    + model.entity() + "', got '" + query.entity() + "'");
        }
        queryBuilder.build(renderContext, model, query, maxLimit);
    }

    /**
     * The ClickHouse client materializes {@code Array(...)} values as its internal
     * {@link BinaryStreamReader.ArrayValue} wrapper, which Jackson would serialize by its getters
     * ({@code {"array": [...], "arrayOfObjects": [...]}}) instead of as a JSON array. Unwrap it to a
     * plain {@link List} so array values serialize as the JSON arrays the API contract promises.
     *
     * <p>The unwrap is <em>recursive</em>: an {@code object} ({@code JSON}) cell arrives here already
     * rebuilt into its nested document by {@link JsonDocuments} (on both read paths, collected and
     * streamed), and its members may still carry the same wrapper, so a claims blob like
     * {@code {"roles": ["admin"]}} would otherwise serialize with the wrapper's getters in place of
     * the inner array. Containers are rebuilt only when a nested value actually changes, so scalar
     * cells (the overwhelming majority) cost one type check and no allocation.
     *
     * <p>An {@code Enum8}/{@code Enum16} cell arrives as {@code BinaryStreamReader.EnumValue}, which
     * <b>extends {@link Number}</b> — so Jackson serializes it as a JSON <em>number</em> and writes its
     * {@code toString()} (the value's name) unquoted, producing {@code {"status":running}}: not merely
     * an odd rendering but <b>malformed JSON</b> that a strict client cannot parse. Unwrapping it to
     * {@code getName()} yields the plain string the contract promises. The Arrow and Flight paths are
     * unaffected — they coerce a string column through {@code value.toString()}, which already reads
     * the name — so this normalization is what keeps the JSON surfaces in step with them.
     *
     * <p>{@code null} is an expected input, not an anomaly: a JSON cell routinely carries null members
     * ({@code {"sub": null}}) and null array elements ({@code ["a", null]}), and a pattern switch throws
     * {@link NullPointerException} on a null selector unless it declares a {@code case null} label.
     * Nulls pass through unchanged so they serialize as JSON nulls.
     */
    private static Object normalize(Object value) {
        return switch (value) {
            case null -> null;
            case BinaryStreamReader.ArrayValue array -> normalizeList(array.asList());
            case BinaryStreamReader.EnumValue enumValue -> enumValue.getName();
            case Map<?, ?> map -> normalizeMap(map);
            case List<?> list -> normalizeList(list);
            default -> value;
        };
    }

    private static Object normalizeList(List<?> list) {
        List<Object> copy = null;
        for (int i = 0; i < list.size(); i++) {
            final Object item = list.get(i);
            final Object normalized = normalize(item);
            if (normalized != item && copy == null) {
                copy = new ArrayList<>(list);
            }
            if (copy != null) {
                copy.set(i, normalized);
            }
        }
        return copy == null ? list : copy;
    }

    private static Object normalizeMap(Map<?, ?> map) {
        Map<Object, Object> copy = null;
        for (final Map.Entry<?, ?> entry : map.entrySet()) {
            final Object normalized = normalize(entry.getValue());
            if (normalized != entry.getValue() && copy == null) {
                copy = new LinkedHashMap<>(map);
            }
            if (copy != null) {
                copy.put(entry.getKey(), normalized);
            }
        }
        return copy == null ? map : copy;
    }

    /**
     * Runs an already-built composite SQL statement (joins, derived tables, subqueries — see
     * {@code CompositeQueryBuilder}) under {@code extra} merged over the user-read {@link FinalSettings}, and
     * returns its rows as a page with no total count (SQL has no total-count opt-in). The statement was
     * rendered by the same builder every block of it would use on its own, so the materialization is the
     * shared one too. Cross-partition: a composite plan whose every entity is partition-local goes through
     * {@link #executeComposite(SelectQuery, QuerySettings, boolean)}.
     */
    public QueryResultPage executeComposite(SelectQuery<Record> select, QuerySettings extra) {
        return executeComposite(select, extra, false);
    }

    /**
     * As {@link #executeComposite(SelectQuery, QuerySettings)}, deduplicating inside each partition when
     * {@code partitionLocal} — which the caller asserts only when the plan reads at least one entity final and
     * <em>every</em> entity it reads final is partition-local, since one statement carries one setting.
     */
    public QueryResultPage executeComposite(SelectQuery<Record> select, QuerySettings extra, boolean partitionLocal) {
        // Translation refuses a computed field anywhere in a composite plan, since an enclosing block would read its
        // stand-in; the render guard in run() asserts it, rather than let a raw tuple reach the caller.
        final QuerySettings settings = rowPolicies.apply(FinalSettings.mergedOver(FinalSettings.userRead(partitionLocal), extra));
        return replicas.queryWithin(spent -> new QueryResultPage(outputColumns(select),
                run(select, forAttempt(settings, spent), "composite", ComputedFieldCompleter.Surface.QUERY, null), null));
    }

    /** {@code settings} for one attempt of a user query: unchanged on the first, with what is left of the ceiling after. */
    private static QuerySettings forAttempt(QuerySettings settings, Duration spent) {
        return spent.isZero() ? settings : ClickHouseBudget.remainingTime(settings, spent);
    }

    /**
     * Runs a pre-built scan-mode {@link SelectQuery} (source-only keyset seek, assembled by the
     * enrichment scan) under {@code final = 1} and returns the rows as ordered field-name → value
     * maps, sharing {@link #execute}'s materialization so every projected column is present and
     * array cells are normalized. Cross-partition, having no model to consult.
     */
    public List<Map<String, Object>> executeScan(SelectQuery<Record> select) {
        return executeScan(select, new QuerySettings());
    }

    /**
     * As {@link #executeScan(SelectQuery, QuerySettings)} for a statement over {@code model}'s entity, so the
     * read deduplicates inside each partition when the model is partition-local. Every pipeline read holds
     * the model it rendered its joins from; one that is tagged ({@code PipelineReadBudget}, the aggregate preview) goes
     * through {@link #executeScan(SelectQuery, QuerySettings, QueryEntityModel, StatementTag)}.
     */
    public List<Map<String, Object>> executeScan(SelectQuery<Record> select, QuerySettings extra, QueryEntityModel model) {
        return scan(select, extra, model.partitionLocal(), null);
    }

    /**
     * As {@link #executeScan(SelectQuery, QuerySettings, QueryEntityModel)} for a statement run on a pipeline's behalf
     * under {@code tag} (whose id {@code extra} already carries): every request-body rebuild statement the read's
     * computed fields cost gets a fresh {@code adas-{pipeline}-{stage}-rebuild-{uuid}} id of its own, so it can be
     * attributed to the pipeline in {@code system.query_log}. The thread's MDC keeps the triggering statement's id, which
     * is the one the call's outcome line describes.
     */
    public List<Map<String, Object>> executeScan(SelectQuery<Record> select, QuerySettings extra, QueryEntityModel model,
            StatementTag tag) {
        return scan(select, extra, model.partitionLocal(), new StatementTag(tag.pipeline(), tag.stage() + "-rebuild"));
    }

    /**
     * As {@link #executeScan(SelectQuery)}, with caller-supplied settings <em>merged over</em>
     * the pipeline {@link FinalSettings} so the caller adds to the deduplication rather than replacing it —
     * a scan that silently dropped {@code final = 1} would change its numbers, not just its cost.
     * Cross-partition: prefer {@link #executeScan(SelectQuery, QuerySettings, QueryEntityModel)} wherever a
     * model is in hand.
     *
     * <p>No production caller is left on this overload or on {@link #executeScan(SelectQuery)}: every
     * pipeline read — the aggregate dry-run preview under its own {@code aggregate.preview.*}, and the
     * refresh probe, enrichment scan, group-fetch and materialize paths under the shared
     * {@code pipeline.budget.*} — supplies settings <em>and</em> the model it rendered against, through
     * {@link #executeScan(SelectQuery, QuerySettings, QueryEntityModel)}. A new pipeline-driven read belongs
     * there, not here: a model-less read is unbudgeted or cross-partition or both, and either is paid for by
     * every other reader on the node rather than by the caller that asked for it. The two model-less
     * overloads survive as the escape hatch for a statement that genuinely has no entity in hand.
     */
    public List<Map<String, Object>> executeScan(SelectQuery<Record> select, QuerySettings extra) {
        return scan(select, extra, false, null);
    }

    private List<Map<String, Object>> scan(SelectQuery<Record> select, QuerySettings extra, boolean partitionLocal, StatementTag rebuild) {
        ReplicaScope.requirePipelineRun("pipeline scan");
        return run(select, FinalSettings.pipelineRead(extra, partitionLocal), "scan", ComputedFieldCompleter.Surface.PIPELINE, rebuild);
    }

    private List<Map<String, Object>> run(SelectQuery<Record> select, QuerySettings settings, String kind,
            ComputedFieldCompleter.Surface surface, StatementTag rebuild) {
        final String sql = render(select);
        SqlLog.LOG.debug("Executing {} query: {}", kind, sql);
        final long startedAt = System.nanoTime();
        final List<Map<String, Object>> rows = materialize(sql, select, settings);
        complete(select, rows, settings, startedAt, surface, rebuild);
        log.debug("{} query returned {} row(s)", kind, rows.size());
        return rows;
    }

    /**
     * Runs {@code sql} under {@code settings} (always the pipeline or user-read {@link FinalSettings} plus whatever the call
     * site merged over it) and materializes the result as ordered field-name → value maps. The ClickHouse
     * client's {@code getValues()} omits columns whose value is null in a given row, which would silently
     * drop a projected column (e.g. an unmatched LEFT-JOINed enrichment column) from that row's map — so
     * every projected column is seeded to null and the record's actual (non-null,
     * {@link #normalize normalized}) values overwrite the seeds. (Null cells survive serialization via the
     * JsonMapper's ALWAYS content inclusion.)
     *
     * <p>A {@code JSON} cell is rebuilt into the nested document it stores before it is normalized, as the streamed
     * read rebuilds it ({@link JsonDocuments#values}): the client decodes it as a flat map keyed by dotted path.
     *
     * <p>A computed field's stand-in cells are left as they are here and replaced afterwards by {@link #complete}.
     */
    private List<Map<String, Object>> materialize(String sql, SelectQuery<Record> select, QuerySettings settings) {
        final List<String> outputColumns = outputColumns(select);
        final List<Map<String, Object>> rows = new ArrayList<>();
        for (final GenericRecord record : clickHouse.query(sql, settings)) {
            rows.add(row(outputColumns, JsonDocuments.values(record)));
        }
        return rows;
    }

    /** One record's values as an ordered field-name → value map: every output column seeded to null, its values normalized. */
    private static Map<String, Object> row(List<String> outputColumns, Map<String, Object> values) {
        final Map<String, Object> row = new LinkedHashMap<>(outputColumns.size());
        outputColumns.forEach(col -> row.put(col, null));
        values.forEach((col, value) -> row.put(col, normalize(value)));
        return row;
    }

    /** Where a streamed read delivers its rows (see {@link #stream}). */
    @FunctionalInterface
    public interface BatchSink {

        /** The output column names, in order, once before the statement is sent; a sink that needs no header ignores them. */
        default void columns(List<String> names) {
        }

        /** One group of completed rows, in statement order. The list is reused once this returns. */
        void batch(List<Map<String, Object>> rows);
    }

    /**
     * Translates and runs {@code query} as {@link #execute(QueryEntityModel, StructuredQuery, int, QuerySettings)} does,
     * but with its page rendered exactly as stated ({@link StructuredQueryBuilder#UNBOUNDED_LIMIT}) and its rows handed to
     * {@code sink} in groups as ClickHouse produces them, never held whole: a group ends at {@code batchRows} rows or at
     * {@code query.stream.group-max-bytes} estimated (see {@link Group}). Each group's computed fields are completed before it is handed
     * over, under bounds of its own and what is left of {@code extra}'s wall-clock ceiling. No total count is taken. The
     * re-run on the primary happens only while no group was handed over.
     */
    public void stream(QueryEntityModel model, StructuredQuery query, QuerySettings extra, int batchRows, BatchSink sink) {
        if (query == null) {
            throw new QueryValidationException("query must not be null");
        }
        if (!model.entity().equals(query.entity())) {
            throw new QueryValidationException("the " + model.entity() + " query model only supports entity '"
                    + model.entity() + "', got '" + query.entity() + "'");
        }
        final boolean partitionLocal = model.partitionLocal() && queryBuilder.readsFinal(model, query);
        final QuerySettings settings = rowPolicies.apply(FinalSettings.mergedOver(FinalSettings.userRead(partitionLocal), extra));
        streamed(queryBuilder.build(renderContext, model, query, StructuredQueryBuilder.UNBOUNDED_LIMIT), settings, batchRows,
                sink, model.entity());
    }

    /**
     * As {@link #stream} for an already-built composite statement, which the caller rendered with
     * {@link StructuredQueryBuilder#UNBOUNDED_LIMIT}; settings as {@link #executeComposite(SelectQuery, QuerySettings, boolean)}.
     */
    public void streamComposite(SelectQuery<Record> select, QuerySettings extra, boolean partitionLocal, int batchRows,
            BatchSink sink) {
        final QuerySettings settings = rowPolicies.apply(FinalSettings.mergedOver(FinalSettings.userRead(partitionLocal), extra));
        streamed(select, settings, batchRows, sink, "composite");
    }

    private void streamed(SelectQuery<Record> select, QuerySettings settings, int batchRows, BatchSink sink, String kind) {
        final String sql = render(select);
        SqlLog.LOG.debug("Streaming {} query: {}", kind, sql);
        final List<String> outputColumns = outputColumns(select);
        sink.columns(outputColumns);
        final List<String> bodies = ComputedFieldCompleter.slots(select.getSelect()).stream()
                .filter(slot -> slot.kind() == ComputedField.Kind.BODY).map(ComputedFieldCompleter.Slot::column).toList();
        final AtomicBoolean sent = new AtomicBoolean();
        final AtomicLong rowCount = new AtomicLong();
        replicas.queryWithin(spent -> {
            final long startedAt = System.nanoTime() - spent.toNanos();
            // A copy: the first attempt's settings are the caller's own object, which the rebuild is handed later.
            final QuerySettings attempt = FinalSettings.mergedOver(new QuerySettings(), forAttempt(settings, spent));
            attempt.setQueryId(QUERY_STREAM.mint());
            final Group group = new Group(batchRows, bodies, streamGroups);
            final Runnable flush = () -> {
                // The unreduced settings, as execute passes: startedAt already carries what a failed attempt spent.
                complete(select, group.rows, settings, startedAt, ComputedFieldCompleter.Surface.QUERY, null);
                group.completed();
                sent.set(true);
                rowCount.addAndGet(group.rows.size());
                sink.batch(group.rows);
                group.clear();
            };
            clickHouse.stream(sql, attempt, values -> {
                final Map<String, Object> row = row(outputColumns, values);
                final long size = estimate(row);
                if (group.overflowsWith(size)) {
                    flush.run();
                }
                group.add(row, size);
                if (group.full()) {
                    flush.run();
                }
            });
            if (!group.rows.isEmpty()) {
                flush.run();
            }
            return null;
        }, () -> !sent.get());
        log.debug("Streamed {} query returned {} row(s)", kind, rowCount.get());
    }

    /**
     * The group a streamed read is filling. It ends at {@code batchRows} rows or once its rows are estimated at
     * {@code query.stream.group-max-bytes} (the cap), whichever comes first; a row that would take it past the cap starts
     * the next group. Nothing is read from ClickHouse while the sink hands a group to its client, so a client must take one
     * group within ClickHouse's {@code http_send_timeout}. Rows are never split or reordered. The estimate is not the
     * group's bytes on the wire, and a group can be larger: a single row estimated above the cap is a group of its own, and
     * for a rebuilt body see below.
     *
     * <p>A rebuilt body exists only once its group is completed: as read, its stand-in cell carries the row's own stored
     * part. So for a statement projecting one, each row counts as the larger of its own size as read and the average
     * completed row last measured, and until a group is measured each holds up to {@code query.stream.rebuilt-group-start-rows}
     * rows (no more than {@code batchRows}) whatever they rebuild to. The average is the latest completed group's, over its
     * rows that have a body; a group with none measures nothing. A later group is larger than the cap when its rows rebuild
     * to more than that average. A statement projecting no rebuilt body (the status alone included) pays neither.
     */
    private static final class Group {

        private final List<Map<String, Object>> rows;
        private final int batchRows;
        private final long maxBytes;
        private final int startRows;
        /** The output columns that carry a rebuilt body; empty when the statement projects none. */
        private final List<String> bodies;
        /** The rows' counted size: as read, or for a rebuilt body no less than {@link #average} each. */
        private long size;
        /** The average completed row last measured; a rebuilt body tracks its history, not its stored part. */
        private long average;
        private boolean measured;

        Group(int batchRows, List<String> bodies, QueryStreamProperties limits) {
            this.rows = new ArrayList<>(batchRows);
            this.batchRows = batchRows;
            this.maxBytes = limits.groupMaxBytes();
            this.startRows = limits.rebuiltGroupStartRows();
            this.bodies = bodies;
        }

        /** Whether a row of {@code rowSize} would take the group past the cap, so the group must end before it. */
        boolean overflowsWith(long rowSize) {
            return !rows.isEmpty() && size + Math.max(rowSize, average) > maxBytes;
        }

        void add(Map<String, Object> row, long rowSize) {
            rows.add(row);
            size += Math.max(rowSize, average);
        }

        boolean full() {
            final int maxRows = !bodies.isEmpty() && !measured ? Math.min(batchRows, startRows) : batchRows;
            return rows.size() >= maxRows || size >= maxBytes;
        }

        /**
         * After the group's computed fields are completed: keeps the average completed row of its rows that have a body.
         * A row with none (no payload row) says nothing of what the next rows rebuild to, so a group of such rows alone
         * leaves the earlier average, or the start-rows limit, in force. A statement projecting no rebuilt body measures nothing.
         */
        void completed() {
            if (bodies.isEmpty()) {
                return;
            }
            long sum = 0;
            int count = 0;
            for (final Map<String, Object> row : rows) {
                if (bodies.stream().anyMatch(column -> row.get(column) != null)) {
                    sum += estimate(row);
                    count++;
                }
            }
            if (count > 0) {
                average = sum / count;
                measured = true;
            }
        }

        void clear() {
            rows.clear();
            size = 0;
        }
    }

    /**
     * A cheap, approximate size of a value as read: a string by its length, a byte array by its length, an array, list,
     * tuple or map by the sum of its elements (a map's values), anything else a small fixed size.
     */
    static long estimate(Object value) {
        return switch (value) {
            case CharSequence text -> text.length();
            case byte[] bytes -> bytes.length;
            case Object[] items -> {
                long sum = 0;
                for (final Object item : items) {
                    sum += estimate(item);
                }
                yield sum;
            }
            case Collection<?> items -> items.stream().mapToLong(StructuredQueryExecutor::estimate).sum();
            // normalize does not recurse into a tuple's elements, so an array inside one arrives still wrapped
            case BinaryStreamReader.ArrayValue array -> estimate(array.asList());
            case Map<?, ?> map -> estimate(map.values());
            case null, default -> 8;
        };
    }

    /**
     * Completes the computed fields {@code select} projects in {@code rows} (see {@link ComputedFieldCompleter}). Every
     * read the service runs passes here once its own statements are done, which is why a computed field is completed
     * here and nowhere else. Each rebuild statement runs under {@code settings} with what is left of their wall-clock
     * ceiling since {@code startedAt}, and is not issued once less than a second is left
     * ({@link ClickHouseBudget#remainingTimeIfAny}): the rebuild shares the read's ceiling rather than earning a fresh
     * floor per statement. The settings never carry the triggering statement's query id: each statement carries a fresh
     * id of its own, minted from {@code rebuild} for a tagged pipeline read and otherwise from {@link #QUERY_REBUILD} or
     * {@link #PIPELINE_REBUILD}, so every rebuild statement can be found in {@code system.query_log}.
     */
    private void complete(SelectQuery<Record> select, List<Map<String, Object>> rows, QuerySettings settings, long startedAt,
            ComputedFieldCompleter.Surface surface, StatementTag rebuild) {
        final List<ComputedFieldCompleter.Slot> slots = ComputedFieldCompleter.slots(select.getSelect());
        if (!slots.isEmpty()) {
            final StatementTag tag = rebuild != null ? rebuild
                    : surface == ComputedFieldCompleter.Surface.QUERY ? QUERY_REBUILD : PIPELINE_REBUILD;
            completer.complete(slots, rows, () -> {
                final QuerySettings left = ClickHouseBudget.remainingTimeIfAny(settings, Duration.ofNanos(System.nanoTime() - startedAt));
                if (left == null) {
                    return null;
                }
                // remainingTime hands back the caller's own object when there was nothing to reduce or drop; never tag that.
                final QuerySettings tagged = left == settings ? FinalSettings.mergedOver(new QuerySettings(), left) : left;
                tagged.setQueryId(tag.mint());
                return tagged;
            }, surface);
        }
    }

    /**
     * {@code select} inlined, as every statement here runs, under the stand-in guard ({@link ComputedField#render}): a
     * computed field's stand-in may render only as one of the select entries {@link #complete} replaces, so a clause
     * that slipped past translation fails the read here instead of computing over the stand-in.
     */
    private static String render(SelectQuery<Record> select) {
        return ComputedField.render(() -> select.getSQL(ParamType.INLINED), ComputedFieldCompleter.slots(select.getSelect()).size());
    }

    /** The statement's projected column names, in order — the key set {@link #materialize} gives every row. */
    private static List<String> outputColumns(SelectQuery<Record> select) {
        return select.getSelect().stream().map(Field::getName).toList();
    }

    /**
     * The {@code count(*)} total, run under what is left of {@code settings}' wall-clock ceiling after the
     * row query took {@code startedAt} to now. The ceiling bounds what the caller waits, not what one
     * statement takes: granting this second statement a fresh one would let a query that opts into
     * {@code include_total} occupy twice the configured budget and hand the caller the very
     * past-its-own-timeout failure the budget exists to remove.
     */
    private Long totalCount(
            QueryEntityModel model, StructuredQuery query, QuerySettings settings, long startedAt) {
        // Total count is meaningful for offset row paging; group counts in aggregate mode are out of scope.
        if (query.mode() == QueryMode.AGGREGATE) {
            return null;
        }
        if (query.page() instanceof OffsetPage offset && offset.includeTotal()) {
            final SelectQuery<Record> countQuery = queryBuilder.buildCount(renderContext, model, query);
            final String countSql = render(countQuery);
            final Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);
            final List<GenericRecord> result =
                    clickHouse.query(countSql, ClickHouseBudget.remainingTime(settings, elapsed));
            return result.isEmpty() ? 0L : firstNumericValue(result.getFirst());
        }
        return null;
    }

    private static long firstNumericValue(GenericRecord record) {
        final Collection<Object> values = record.getValues().values();
        for (final Object value : values) {
            if (value instanceof Number number) {
                return number.longValue();
            }
        }
        return 0L;
    }
}
