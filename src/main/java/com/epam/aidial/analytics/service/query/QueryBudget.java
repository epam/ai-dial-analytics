package com.epam.aidial.analytics.service.query;

import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.ClickHouseBudget;
import com.epam.aidial.analytics.configuration.QueryBudgetProperties;
import com.epam.aidial.analytics.configuration.ResourceBudget;
import com.epam.aidial.analytics.exception.QueryBudgetExceededException;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * The resource ceiling a caller-supplied query runs under, and the translation of ClickHouse's refusal into
 * the query surface's own error. The mechanics are {@link ClickHouseBudget}'s, shared with the dry-run
 * preview's budget; what this class owns is the exception the query surface reports and the remedy it names.
 *
 * <p>The budget is applied as per-query settings at the {@link StructuredQueryService} boundary <em>only</em>,
 * through the executor's existing per-call settings seam. The enrichment scan, group-fetch and materialize
 * paths and the aggregate refresh probe share {@code StructuredQueryExecutor} but carry their own ceiling —
 * {@code pipeline.budget.*}, via
 * {@link com.epam.aidial.analytics.service.pipeline.PipelineReadBudget} — because the caller and the remedy
 * differ: this message tells a caller to narrow their query, which is not something the runner can do. They
 * were once left unbudgeted on the reasoning that their own windows and limits bounded them; a group fetch
 * that read one member and consumed the whole server budget is what retired that reasoning.
 *
 * <p>The Arrow Flight transport keeps the memory ceilings but brings its own wall-clock ceiling,
 * {@code flight.stream-timeout} ({@link #flight}), because a stream may legitimately run for as long as an export takes.
 *
 * <p><b>Spill before refusing.</b> The spill threshold sits strictly below the hard ceiling, so an
 * aggregate-mode query whose state outgrows it goes to disk and finishes slowly; only one that keeps growing
 * past the ceiling is refused.
 */
final class QueryBudget {

    /** Where the REST and DSL surfaces' ceilings are configured, named in their refusal. */
    private static final String QUERY_PROPERTIES = "query.budget.*";

    /** Where the Flight transport's ceilings are configured, named in its refusal. */
    private static final String FLIGHT_PROPERTIES = "flight.stream-timeout, query.budget.*";

    private QueryBudget() {
    }

    /** The budget as ClickHouse query settings, built from {@code query.budget.*}. */
    static QuerySettings settings(ResourceBudget budget) {
        return ClickHouseBudget.settings(budget);
    }

    /**
     * The settings of a statement streamed to its client (the Flight transport's streaming mode): the budget's, plus a
     * sort that spills at the budget's spill threshold, as an aggregation does — a streamed result is the one that can
     * outgrow the memory ceiling in an {@code ORDER BY}. Measured on 26.8: ClickHouse consults
     * {@code max_bytes_before_external_sort} only while {@code max_bytes_ratio_before_external_sort} is {@code 0}; with
     * the ratio at its default, a sort larger than the memory ceiling is refused without spilling.
     */
    static QuerySettings streamSettings(ResourceBudget budget) {
        final QuerySettings settings = settings(budget);
        if (budget.spillThreshold() != null) {
            settings.serverSetting("max_bytes_before_external_sort", String.valueOf(budget.spillThreshold().toBytes()));
            settings.serverSetting("max_bytes_ratio_before_external_sort", "0");
        }
        return settings;
    }

    /**
     * {@code ex} as the Flight ceiling's refusal when the stream failed at or past its deadline. ClickHouse reports a
     * failure partway through a response inside the body, which the client reads as a broken response with no error
     * code, so {@link #translate} cannot recognise the ceiling there; the elapsed time still can.
     */
    static RuntimeException translateStream(RuntimeException ex, ResourceBudget budget, Duration elapsed) {
        final RuntimeException translated = translate(ex, budget);
        if (translated != ex || ex instanceof QueryBudgetExceededException || elapsed.compareTo(budget.timeout()) < 0) {
            return translated;
        }
        return new QueryBudgetExceededException("this query exceeded the " + budget.timeout() + " execution timeout ("
                + FLIGHT_PROPERTIES + "). Narrow the time range or stream less, or have the timeout raised.", ex);
    }

    /** {@code budget}'s memory ceilings under the Flight transport's own wall-clock ceiling. */
    static ResourceBudget flight(QueryBudgetProperties budget, Duration timeout) {
        return new Flight(timeout, budget.maxMemory(), budget.spillThreshold());
    }

    private record Flight(Duration timeout, DataSize maxMemory, DataSize spillThreshold) implements ResourceBudget {}

    /**
     * Translates a ClickHouse refusal into {@link QueryBudgetExceededException} when it is one of the
     * budget's, and rethrows everything else untouched.
     *
     * <p>The message names the ceiling and its configured value so "this query is too expensive" is legible
     * in the response rather than only in a log dive — which matters because "this query got slower" and
     * "this query is refused" are otherwise the same event.
     */
    static RuntimeException translate(RuntimeException ex, ResourceBudget budget) {
        final String configured = budget instanceof Flight ? FLIGHT_PROPERTIES : QUERY_PROPERTIES;
        return ClickHouseBudget.translate(ex, budget, (exceeded, cause) ->
                new QueryBudgetExceededException("this query exceeded " + exceeded
                        + " (" + configured + "). A limit bounds the rows returned, not the rows read: "
                        + "narrow the time range so partitions can be pruned, drop heavy columns from "
                        + "the projection, coarsen the grouping, or have the budget raised.", cause));
    }
}
