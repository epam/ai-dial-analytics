package com.epam.aidial.analytics.service.pull;

import com.clickhouse.client.api.ServerException;
import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.CatalogRowWriter;
import com.epam.aidial.analytics.clickhouse.ClickHouseBudget;
import com.epam.aidial.analytics.clickhouse.ClickHouseClientWrapper;
import com.epam.aidial.analytics.clickhouse.ClickHouseIdentifiers;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaRouter;
import com.epam.aidial.analytics.configuration.PipelineBudgetProperties;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import com.epam.aidial.analytics.service.table.TableDdlRenderer;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * The ClickHouse side of a pull run: the target's rows, read on the primary after syncing it there, and the run's one
 * insert. A statement ClickHouse refuses is reported as unavailable, because the caller can only post again.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PullStore {

    static final String RUNS_TABLE = "pull_runs";

    /** Rows read per statement; a target that only grows is read in parts and filtered to the snapshot's keys. */
    private static final long PART_ROWS = 100_000;

    private final ClickHouseClientWrapper reader;
    private final CatalogRowWriter writer;
    private final ReplicaRouter router;
    private final PipelineBudgetProperties budget;
    private final PullValues values;

    /** Refuses a run up front when its record could not be written, e.g. with ClickHouse migrations off. */
    public void requireRunsTable() {
        final List<GenericRecord> answer = reading(() -> router.onPrimary(List.of(),
                () -> reader.query("EXISTS TABLE " + ClickHouseIdentifiers.quote(RUNS_TABLE), settings())));
        if (answer.isEmpty() || answer.getFirst().getLong(1) == 0) {
            throw new ClickHouseUnavailableException("the table '" + RUNS_TABLE + "' is not provisioned", null);
        }
    }

    /** The target's state as {@code snapshot} is compared with it. */
    public PullState read(PullTarget target, PullSnapshot snapshot) {
        return reading(() -> router.onPrimary(List.of(target.table()), () -> readSynced(target, snapshot)));
    }

    private PullState readSynced(PullTarget target, PullSnapshot snapshot) {
        final PullTarget.History history = target.history();
        final String from = " FROM " + quoted(target.table()) + " FINAL";
        final String open = history == null ? "" : " WHERE isNull(" + quoted(history.validTo()) + ")";
        final long rows = count(from + open);
        final Map<List<Object>, List<PullState.Row>> current = new HashMap<>();
        if (rows > 0) {
            final int[] key = target.key().stream().mapToInt(target.columns()::indexOf).toArray();
            final String select = "SELECT " + jsonColumns(target.columns()) + ", " + millis(quoted(TableDdlRenderer.UPDATED_AT))
                    + " AS __written" + (history == null ? "" : ", " + millis(quoted(history.validFrom())) + " AS __from, toString("
                    + quoted(history.validFromSource()) + ") AS __origin") + from;
            inParts(rows, part -> select + (open.isEmpty() ? " WHERE " : open + " AND ") + partition(target, part), row -> {
                final List<Object> stored = storedValues(target.columns(), row);
                final List<Object> rowKey = PullSnapshotReader.keyOf(stored, key);
                if (history != null || snapshot.records().containsKey(rowKey)) {
                    current.computeIfAbsent(rowKey, k -> new ArrayList<>(1)).add(new PullState.Row(stored,
                            history == null ? null : instant(row, "__from"),
                            history == null ? null : row.getString("__origin"), instant(row, "__written")));
                }
            });
            current.values().stream().filter(versions -> versions.size() > 1)
                    .forEach(versions -> versions.sort(Comparator.comparing(PullState.Row::validFrom)));
        }
        return new PullState(rows, current, history == null || current.keySet().containsAll(snapshot.records().keySet())
                ? Map.of() : closed(target, snapshot, from));
    }

    private Map<List<Object>, PullState.Closed> closed(PullTarget target, PullSnapshot snapshot, String from) {
        final PullTarget.History history = target.history();
        final Map<List<Object>, PullState.Closed> closed = new HashMap<>();
        final long rows = count(from);
        if (rows == 0) {
            return closed;
        }
        final String validFrom = quoted(history.validFrom());
        final String validTo = quoted(history.validTo());
        final String select = "SELECT " + jsonColumns(target.key()) + ", " + millis("max(" + validFrom + ")") + " AS __from, "
                + millis("assumeNotNull(max(" + validTo + "))") + " AS __to, "
                + millis("argMax(" + quoted(TableDdlRenderer.UPDATED_AT) + ", " + validFrom + ")") + " AS __written" + from;
        final String grouping = " GROUP BY " + keyColumns(target) + " HAVING countIf(isNull(" + validTo + ")) = 0";
        inParts(rows, part -> select + " WHERE " + partition(target, part) + grouping, row -> {
            final List<Object> key = storedValues(target.key(), row);
            if (snapshot.records().containsKey(key)) {
                closed.put(key, new PullState.Closed(instant(row, "__from"), instant(row, "__to"), instant(row, "__written")));
            }
        });
        return closed;
    }

    /** Writes every row of the plan in one insert that becomes visible at once. */
    public void write(PullTarget target, PullPlan plan) {
        writing(() -> writer.insertAtOnce(target.table(), plan.changes().stream()
                .flatMap(change -> change.writes().stream()).map(write -> row(target, write))));
    }

    /** Writes the run record. */
    public void writeRun(Map<String, Object> run) {
        writing(() -> writer.insert(RUNS_TABLE, List.of(run)));
    }

    private static Map<String, Object> row(PullTarget target, PullPlan.Write write) {
        final Map<String, Object> row = LinkedHashMap.newLinkedHashMap(target.columns().size() + 3);
        for (int i = 0; i < target.columns().size(); i++) {
            row.put(target.columns().get(i).physical(), write.values().get(i));
        }
        if (target.history() != null) {
            row.put(target.history().validFrom(), PullValues.storedTime(write.validFrom()));
            row.put(target.history().validTo(), write.validTo() == null ? null : PullValues.storedTime(write.validTo()));
            row.put(target.history().validFromSource(), write.validFromSource());
        }
        return row;
    }

    private long count(String from) {
        return reader.query("SELECT count() AS __rows" + from, settings()).getFirst().getLong("__rows");
    }

    private void inParts(long rows, Function<String, String> statement, Consumer<GenericRecord> consumer) {
        final long parts = Math.max(1, Math.ceilDiv(rows, PART_ROWS));
        for (long part = 0; part < parts; part++) {
            reader.query(statement.apply(" % " + parts + " = " + part), settings()).forEach(consumer);
        }
    }

    private static String partition(PullTarget target, String part) {
        return "cityHash64(" + keyColumns(target) + ")" + part;
    }

    private static String keyColumns(PullTarget target) {
        return target.key().stream().map(column -> quoted(column.physical())).collect(Collectors.joining(", "));
    }

    private static String jsonColumns(List<PullTarget.Column> columns) {
        return IntStream.range(0, columns.size())
                .mapToObj(i -> "toJSONString(" + readable(columns.get(i)) + ") AS __c" + i)
                .collect(Collectors.joining(", "));
    }

    /** ClickHouse's {@code toJSONString} fails on a null of a nullable enum, so an enum is read as its text. */
    private static String readable(PullTarget.Column column) {
        final String name = quoted(column.physical());
        return column.mapping().getType() == QueryFieldType.ENUM ? "CAST(" + name + ", 'Nullable(String)')" : name;
    }

    private List<Object> storedValues(List<PullTarget.Column> columns, GenericRecord row) {
        final List<Object> stored = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            stored.add(values.fromStored(columns.get(i).mapping(), row.getString("__c" + i)));
        }
        return stored;
    }

    private static String millis(String expression) {
        return "toUnixTimestamp64Milli(" + expression + ")";
    }

    private static Instant instant(GenericRecord row, String column) {
        return Instant.ofEpochMilli(row.getLong(column));
    }

    private static String quoted(String identifier) {
        return ClickHouseIdentifiers.quote(identifier);
    }

    private QuerySettings settings() {
        final QuerySettings settings = ClickHouseBudget.settings(budget);
        settings.serverSetting("date_time_output_format", "simple");
        settings.serverSetting("output_format_json_quote_decimals", "0");
        return settings;
    }

    private static <T> T reading(Supplier<T> statement) {
        try {
            return statement.get();
        } catch (ClickHouseQueryException ex) {
            throw new ClickHouseUnavailableException("ClickHouse refused a read of a pull run", ex);
        }
    }

    private static void writing(Runnable statement) {
        try {
            statement.run();
        } catch (ClickHouseQueryException ex) {
            // The cause is dropped, all but its type: an insert's refusal quotes the row it failed on.
            log.warn("ClickHouse refused an insert of a pull run ({})", code(ex));
            throw new ClickHouseUnavailableException("ClickHouse refused an insert of a pull run", null);
        }
    }

    private static String code(Throwable ex) {
        return ExceptionUtils.getThrowableList(ex).stream().filter(ServerException.class::isInstance).findFirst()
                .map(cause -> "ClickHouse code " + ((ServerException) cause).getCode()).orElse("no server code");
    }
}
