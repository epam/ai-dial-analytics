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
 * <p>The Arrow Flight transport and a streamed CSV export keep the memory ceilings but bring their own wall-clock
 * ceiling, {@code flight.stream-timeout} and {@code query.csv.stream-timeout} ({@link #withTimeout}), because a stream
 * may legitimately run for as long as an export takes.
 *
 * <p><b>Spill before refusing.</b> The spill threshold sits strictly below the hard ceiling, so an
 * aggregate-mode query whose state outgrows it goes to disk and finishes slowly; only one that keeps growing
 * past the ceiling is refused.
 */
final class QueryBudget {

    /** Where the REST and DSL surfaces' ceilings are configured, named in their refusal. */
    private static final String QUERY_PROPERTIES = "query.budget.*";

    /** Where the Flight transport's wall-clock ceiling is configured, named in its refusal. */
    static final String FLIGHT_TIMEOUT = "flight.stream-timeout";

    private QueryBudget() {
    }

    /** The budget as ClickHouse query settings, built from {@code query.budget.*}. */
    static QuerySettings settings(ResourceBudget budget) {
        return ClickHouseBudget.settings(budget);
    }

    /**
     * The settings of a statement streamed to its client (Flight's streaming mode, a streamed CSV export): the budget's, plus a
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

    /** {@code budget}'s memory ceilings under the Flight transport's own wall-clock ceiling. */
    static ResourceBudget flight(QueryBudgetProperties budget, Duration timeout) {
        return withTimeout(budget, timeout, FLIGHT_TIMEOUT);
    }

    /**
     * {@code budget}'s memory ceilings under a surface's own wall-clock ceiling, {@code timeout}, configured as
     * {@code timeoutProperty}, which a refusal at that ceiling names; a memory refusal still names {@code query.budget.*}.
     */
    static ResourceBudget withTimeout(QueryBudgetProperties budget, Duration timeout, String timeoutProperty) {
        return new OwnTimeout(timeout, budget.maxMemory(), budget.spillThreshold(), timeoutProperty);
    }

    private record OwnTimeout(Duration timeout, DataSize maxMemory, DataSize spillThreshold, String timeoutProperty)
            implements ResourceBudget {}

    /**
     * Translates a ClickHouse refusal into {@link QueryBudgetExceededException} when it is one of the
     * budget's, and rethrows everything else untouched.
     *
     * <p>The message names the ceiling and its configured value so "this query is too expensive" is legible
     * in the response rather than only in a log dive — which matters because "this query got slower" and
     * "this query is refused" are otherwise the same event. It names the property that sets the ceiling exceeded: a
     * surface's own timeout property for its wall-clock ceiling, {@code query.budget.*} otherwise.
     */
    static RuntimeException translate(RuntimeException ex, ResourceBudget budget) {
        return ClickHouseBudget.translate(ex, budget, (ceiling, exceeded, cause) ->
                new QueryBudgetExceededException("this query exceeded " + exceeded
                        + " (" + configured(budget, ceiling) + "). A limit bounds the rows returned, not the rows read: "
                        + "narrow the time range so partitions can be pruned, drop heavy columns from "
                        + "the projection, coarsen the grouping, or have the budget raised.", cause));
    }

    /** The property that sets {@code ceiling} of {@code budget}. */
    private static String configured(ResourceBudget budget, ClickHouseBudget.Ceiling ceiling) {
        return ceiling == ClickHouseBudget.Ceiling.TIME && budget instanceof OwnTimeout own ? own.timeoutProperty() : QUERY_PROPERTIES;
    }
}
