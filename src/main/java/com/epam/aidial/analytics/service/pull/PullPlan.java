package com.epam.aidial.analytics.service.pull;

import java.time.Instant;
import java.util.List;

/**
 * What one snapshot would do to the target.
 *
 * @param changes accepted changes; empty when the target already equals the snapshot
 * @param counts  the counts a response and a run record carry
 * @param heldBy  the guards that would hold the run, by declared name
 * @param digest  {@code sha256:…} over the generation and the changes; independent of record order and of the clock
 */
public record PullPlan(List<Change> changes, Counts counts, List<String> heldBy, String digest) {

    public static final String GUARD_MAX_CLOSED = "max_closed_percent";
    public static final String GUARD_ALLOW_EMPTY = "allow_empty";

    /**
     * Whether there is anything to confirm: a change, or an empty snapshot over a filled target, which removes nothing in
     * {@code latest} mode and is suspicious all the same.
     */
    public boolean needsConfirmation() {
        return !changes.isEmpty() || heldBy.contains(GUARD_ALLOW_EMPTY);
    }

    public long rowsToWrite() {
        return changes.stream().mapToLong(change -> change.writes().size()).sum();
    }

    /** What happens to a record. */
    public enum Op {
        ADD, CHANGE, REMOVE
    }

    /**
     * One accepted change.
     *
     * @param before    the stored values, or {@code null} for an added record
     * @param after     the snapshot's values, or {@code null} for a removed record
     * @param repaired  the starts of surplus open versions this change closes
     * @param writes    the rows to insert
     */
    public record Change(Op op, List<Object> key, List<Object> before, List<Object> after, Instant changedAt,
            List<Instant> repaired, List<Write> writes) {
    }

    /** One row to insert; the last three are {@code null} in {@code latest} mode. */
    public record Write(List<Object> values, Instant validFrom, Instant validTo, String validFromSource) {
    }

    /** The counts of a run; see "Snapshot response" of the {@code pull-pipeline} capability. */
    public record Counts(long records, long open, long added, long changed, long removed, long deferred) {
    }
}
