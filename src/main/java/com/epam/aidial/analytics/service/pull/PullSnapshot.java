package com.epam.aidial.analytics.service.pull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A validated snapshot: its {@code as_of} time, when one is declared, and its records by key, in document order.
 *
 * @param asOf    when the source built the snapshot, or {@code null} without {@code source.as_of}
 * @param records the records by the canonical values of their key columns
 */
public record PullSnapshot(Instant asOf, Map<List<Object>, Entry> records) {

    /**
     * One record.
     *
     * @param values    canonical values, in the order of {@link PullTarget#columns()}
     * @param changedAt the source's edit time, or {@code null} when it is null or not declared
     */
    public record Entry(List<Object> values, Instant changedAt) {
    }
}
