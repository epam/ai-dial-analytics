package com.epam.aidial.analytics.service;

import com.epam.aidial.analytics.clickhouse.UsageLogWriter;

import java.util.List;
import java.util.Map;

/**
 * Sends one batch of rows to one target table: {@link UsageLogWriter#insert(String, List)}, or a wrapper around it that
 * an ingest path puts between its sinks and the writer — the poller's insert permit
 * ({@link BlobPollingService}) — without the sinks knowing.
 */
@FunctionalInterface
interface BatchInserter {

    /** Inserts {@code rows} into {@code table}, failing as {@link UsageLogWriter#insert(String, List)} does. */
    void insert(String table, List<Map<String, Object>> rows);

    /** The writer itself, resolved on each call. */
    static BatchInserter of(UsageLogWriter writer) {
        return (table, rows) -> writer.insert(table, rows);
    }
}
