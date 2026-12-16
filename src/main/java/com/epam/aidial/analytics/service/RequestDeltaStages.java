package com.epam.aidial.analytics.service;

import com.epam.aidial.analytics.clickhouse.UsageLogWriter;
import com.epam.aidial.analytics.configuration.SyncProperties;
import com.epam.aidial.analytics.sync.delta.ClickHouseParentLookup;
import com.epam.aidial.analytics.sync.delta.ParallelWork;
import com.epam.aidial.analytics.sync.delta.RequestBodyMode;
import com.epam.aidial.analytics.sync.delta.RequestDeltaEncoder;
import com.epam.aidial.analytics.sync.mapping.ColumnMapping;
import com.epam.aidial.analytics.sync.mapping.SensitiveColumnPolicy;
import com.epam.aidial.analytics.sync.mapping.SyncTarget;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The request-delta {@link FlushStage}s of the configured targets under {@code sync.request-body-mode=whole-with-path}
 * or {@code delta}. Under {@code whole} there are none, and no body is parsed.
 *
 * <p>A target gets a stage when its mapping maps {@code request_body}, {@code project_id} and {@code user_hash} and its
 * table has the request-delta columns: that is what a payload mapping and table declare (ClickHouse {@code V16}),
 * whatever the operator named the table. The table is checked once, on the stage's first flush: by then the startup
 * migrations have run, which they have not while this bean is built. One encoder per such table, built once at
 * startup, so its path cache outlives a run and the poller, the scheduled sync and a backfill all see each other's
 * writes. Under {@code whole-with-path} the stage only stamps chat requests with their path (and a large body that is not JSON with its body hash), so a row
 * stored whole can still be a parent (see {@link RequestDeltaEncoder}). Under {@code delta} with no target qualifying,
 * startup logs a warning: the setting would otherwise do nothing, silently. A target whose {@code request_body},
 * {@code project_id} or {@code user_hash} is excluded by {@code sync.sensitive-columns} no longer maps all three and gets no
 * stage, so its chain and cache-marker columns keep their defaults; when that leaves no stage at all, the warning names
 * the setting and the columns it left out rather than the mappings. Under {@code delta} a
 * stage moves a chat request's cache markers into {@code request_cache_control}, so a qualifying target that leaves that
 * column out fails startup: writing it would store an excluded column, and dropping the markers would break rebuilds.
 */
@Component
@Slf4j
public class RequestDeltaStages {

    /** Written paths remembered per payload table; a few hundred bytes each. */
    static final int PATH_CACHE_ENTRIES = 200_000;

    private static final String REQUEST_CACHE_CONTROL = "request_cache_control";

    private static final Set<String> REQUIRED_COLUMNS = Set.of("request_body", "project_id", "user_hash");

    /** The columns the stage writes beyond the mapping: what a payload table gains in ClickHouse V16. */
    private static final Set<String> REQUIRED_TABLE_COLUMNS = Set.of(
            "request_hash", "request_parent_hash", "request_ancestor_hashes", REQUEST_CACHE_CONTROL);

    private final Map<String, FlushStage> stages;

    /** Stages whose per-row steps run on the calling thread. */
    public RequestDeltaStages(SyncProperties properties, List<SyncTarget> targets, UsageLogWriter writer, MeterRegistry registry) {
        this(properties, targets, writer, registry, ParallelWork.SEQUENTIAL);
    }

    /**
     * @param parallel where each encoder runs its per-row steps ({@code sync.ingest-threads}); the rows it writes do not
     *                 depend on it
     */
    @Autowired
    public RequestDeltaStages(SyncProperties properties, List<SyncTarget> targets, UsageLogWriter writer, MeterRegistry registry,
                              ParallelWork parallel) {
        Map<String, FlushStage> byTable = new LinkedHashMap<>();
        RequestBodyMode mode = properties.requestBodyMode();
        if (mode != RequestBodyMode.WHOLE) {
            for (SyncTarget target : targets) {
                Set<String> columns = target.mapping().columns().stream().map(ColumnMapping::column).collect(Collectors.toSet());
                if (columns.containsAll(REQUIRED_COLUMNS)) {
                    if (mode == RequestBodyMode.DELTA && target.excludedColumns().contains(REQUEST_CACHE_CONTROL)) {
                        throw new IllegalStateException("sync.request-body-mode=delta cannot store request bodies of ingest target table '"
                                + target.table() + "' while " + SensitiveColumnPolicy.SETTING + " leaves out "
                                + REQUEST_CACHE_CONTROL + ": delta moves a request's cache markers there. Name "
                                + REQUEST_CACHE_CONTROL + " alongside request_body, leave both out, or use "
                                + "whole or whole-with-path");
                    }
                    RequestDeltaEncoder encoder = new RequestDeltaEncoder(mode, new ClickHouseParentLookup(writer, target.table()),
                            PATH_CACHE_ENTRIES, registry, target.table(), Clock.systemUTC(), parallel);
                    byTable.put(target.table(), new CheckedStage(encoder, writer, target.table()));
                }
            }
            Set<String> excludedRequired = targets.stream().flatMap(t -> t.excludedColumns().stream())
                    .filter(REQUIRED_COLUMNS::contains).collect(Collectors.toCollection(TreeSet::new));
            if (byTable.isEmpty() && !excludedRequired.isEmpty()) {
                log.warn("sync.request-body-mode={} has no effect: with {} leaving {} out, no ingest target's mapping maps all of {}",
                        mode.name().toLowerCase(Locale.ROOT).replace('_', '-'), SensitiveColumnPolicy.SETTING, excludedRequired, REQUIRED_COLUMNS);
            } else if (byTable.isEmpty() && mode == RequestBodyMode.DELTA) {
                log.warn("sync.request-body-mode=delta has no effect: no ingest target's mapping maps all of {}", REQUIRED_COLUMNS);
            }
        }
        this.stages = Map.copyOf(byTable);
    }

    /**
     * A stage that first makes sure its table physically has the request-delta columns. The mapping alone is not
     * enough: a custom target mapping {@code request_body} onto a table without them, or the payload table before
     * {@code V16} was applied, would have its bodies cut while the insert drops the chain columns, leaving rows that can
     * never be rebuilt. The table is described once, on the first flush, whatever {@code sync.validate-schema} says; a
     * table without the columns gets no rewriting from then on. A failed describe fails that flush like any other
     * ClickHouse error, before any body is cut, and is retried on the next one.
     */
    private static final class CheckedStage implements FlushStage {

        private final RequestDeltaEncoder encoder;
        private final UsageLogWriter writer;
        private final String table;
        private volatile Boolean hasColumns;

        CheckedStage(RequestDeltaEncoder encoder, UsageLogWriter writer, String table) {
            this.encoder = encoder;
            this.writer = writer;
            this.table = table;
        }

        @Override
        public Written prepare(List<Map<String, Object>> rows) {
            if (!hasColumns()) {
                return Written.NONE;
            }
            RequestDeltaEncoder.Encoding encoding = encoder.encode(rows);
            return new Written() {
                @Override
                public void written(Set<Map<String, Object>> notStored) {
                    encoding.written(notStored);
                }

                @Override
                public void isolate(Function<Map<String, Object>, ?> partOf) {
                    encoding.isolate(partOf);
                }
            };
        }

        private boolean hasColumns() {
            Boolean known = hasColumns;
            if (known == null) {
                known = writer.describeTable(table).keySet().containsAll(REQUIRED_TABLE_COLUMNS);
                if (!known) {
                    log.warn("Target {} maps a request body but lacks the request-delta columns {}; its bodies are stored as mapped",
                            table, REQUIRED_TABLE_COLUMNS);
                }
                hasColumns = known;
            }
            return known;
        }
    }

    private RequestDeltaStages(Map<String, FlushStage> stages) {
        this.stages = stages;
    }

    /** No stages: every body is stored whole. */
    static RequestDeltaStages none() {
        return new RequestDeltaStages(Map.of());
    }

    /** Target table → its stage, for the tables that have one. */
    Map<String, FlushStage> byTable() {
        return stages;
    }
}
