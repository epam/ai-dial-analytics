package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.pull.PullPlan.Change;
import com.epam.aidial.analytics.service.pull.PullPlan.Op;
import com.epam.aidial.analytics.service.pull.PullPlan.Write;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compares one snapshot with the target and decides every row to write. It reads no clock and no store, so the same
 * input gives the same plan. The rules are the requirements of the {@code pull-pipeline} capability, from "What counts
 * as a change" to "Guards hold a suspicious change".
 */
public final class PullComparison {

    private static final String FROM_SOURCE = "source";
    private static final String OBSERVED = "observed";

    private final PullSpec spec;
    private final PullTarget target;
    private final PullSnapshot snapshot;
    private final PullState state;
    private final Instant now;
    private final boolean history;
    private final List<Change> changes = new ArrayList<>();
    private long added;
    private long changed;
    private long removed;
    private long deferred;

    private PullComparison(PullSpec spec, PullTarget target, PullSnapshot snapshot, PullState state, Instant now) {
        this.spec = spec;
        this.target = target;
        this.snapshot = snapshot;
        this.state = state;
        this.now = now;
        this.history = spec.keepsHistory();
    }

    /**
     * @param spec       the declaration with its defaults filled in
     * @param generation the declaration's generation, which the digest covers
     * @param now        the run's time, in milliseconds; the start of a version whose edit time is unknown
     */
    public static PullPlan plan(PullSpec spec, long generation, PullTarget target, PullSnapshot snapshot, PullState state,
            Instant now, JsonMapper jsonMapper) {
        final PullComparison comparison = new PullComparison(spec, target, snapshot, state, now);
        comparison.compare();
        final List<String> heldBy = comparison.guards();
        return new PullPlan(List.copyOf(comparison.changes),
                new PullPlan.Counts(snapshot.records().size(), state.rows(), comparison.added, comparison.changed,
                        comparison.removed, comparison.deferred),
                heldBy, digest(generation, comparison.changes, snapshot.records().isEmpty(), jsonMapper));
    }

    private void compare() {
        for (final Map.Entry<List<Object>, PullSnapshot.Entry> entry : snapshot.records().entrySet()) {
            final List<PullState.Row> rows = state.current().get(entry.getKey());
            if (rows == null) {
                add(entry.getKey(), entry.getValue());
            } else {
                compareRecord(entry.getKey(), entry.getValue(), rows);
            }
        }
        if (history) {
            state.current().forEach((key, rows) -> {
                if (!snapshot.records().containsKey(key)) {
                    remove(key, rows);
                }
            });
        }
    }

    private void add(List<Object> key, PullSnapshot.Entry entry) {
        final PullState.Closed closed = state.closed().get(key);
        if (closed != null && !accepted(entry.changedAt(), closed.validTo(), closed.writtenAt())) {
            deferred++;
            return;
        }
        added++;
        changes.add(new Change(Op.ADD, key, null, entry.values(), entry.changedAt(), List.of(),
                List.of(history ? opened(entry, closed) : new Write(entry.values(), null, null, null))));
    }

    private Write opened(PullSnapshot.Entry entry, PullState.Closed closed) {
        final Instant edited = entry.changedAt();
        // A version of no length ends where it starts, so its end alone would let the new one take over its key.
        final boolean usable = edited != null && !edited.isAfter(now)
                && (closed == null || !edited.isBefore(closed.validTo()) && edited.isAfter(closed.validFrom()));
        if (usable) {
            return new Write(entry.values(), edited, null, FROM_SOURCE);
        }
        final Instant start = closed == null ? now : latest(now, latest(closed.validFrom().plusMillis(1), closed.validTo()));
        return new Write(entry.values(), start, null, OBSERVED);
    }

    private void compareRecord(List<Object> key, PullSnapshot.Entry entry, List<PullState.Row> rows) {
        final PullState.Row row = rows.getLast();
        final List<Write> writes = new ArrayList<>();
        final List<Instant> repaired = repair(rows, writes);
        final boolean accepted;
        if (differs(row.values(), entry.values())) {
            accepted = accepted(entry.changedAt(), row.validFrom(), row.writtenAt());
            if (!accepted) {
                deferred++;
            }
        } else {
            accepted = false;
        }
        if (!accepted && repaired.isEmpty()) {
            return;
        }
        if (accepted && history) {
            final Instant edited = entry.changedAt();
            final boolean usable = edited != null && !edited.isAfter(now) && edited.isAfter(row.validFrom());
            final Instant start = usable ? edited : latest(now, row.validFrom().plusMillis(1));
            writes.add(new Write(row.values(), row.validFrom(), start, row.validFromSource()));
            writes.add(new Write(entry.values(), start, null, usable ? FROM_SOURCE : OBSERVED));
        } else if (accepted) {
            writes.add(new Write(entry.values(), null, null, null));
        }
        changed++;
        changes.add(new Change(Op.CHANGE, key, row.values(), accepted ? entry.values() : row.values(),
                accepted ? entry.changedAt() : null, repaired, writes));
    }

    private void remove(List<Object> key, List<PullState.Row> rows) {
        final PullState.Row row = rows.getLast();
        final List<Write> writes = new ArrayList<>();
        final List<Instant> repaired = repair(rows, writes);
        if (accepted(null, row.validFrom(), row.writtenAt())) {
            writes.add(new Write(row.values(), row.validFrom(), latest(now, row.validFrom()), row.validFromSource()));
            removed++;
            changes.add(new Change(Op.REMOVE, key, row.values(), null, null, repaired, writes));
            return;
        }
        deferred++;
        if (!repaired.isEmpty()) {
            changed++;
            changes.add(new Change(Op.CHANGE, key, row.values(), row.values(), null, repaired, writes));
        }
    }

    /** Closes every open version but the last where the version after it starts. */
    private static List<Instant> repair(List<PullState.Row> rows, List<Write> writes) {
        final List<Instant> repaired = new ArrayList<>();
        for (int i = 0; i < rows.size() - 1; i++) {
            final PullState.Row row = rows.get(i);
            writes.add(new Write(row.values(), row.validFrom(), rows.get(i + 1).validFrom(), row.validFromSource()));
            repaired.add(row.validFrom());
        }
        return repaired;
    }

    private boolean differs(List<Object> stored, List<Object> seen) {
        for (int i = 0; i < stored.size(); i++) {
            if (!Objects.equals(stored.get(i), seen.get(i))
                    && !target.columns().get(i).source().equals(spec.write().changedAt())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the snapshot may override a version: the record was edited after {@code boundary}, or the snapshot was built
     * after ADAS wrote the version and so cannot be an older view of it. Without {@code source.as_of}, always.
     */
    private boolean accepted(Instant changedAt, Instant boundary, Instant writtenAt) {
        return snapshot.asOf() == null || changedAt != null && boundary != null && changedAt.isAfter(boundary)
                || snapshot.asOf().isAfter(writtenAt);
    }

    private List<String> guards() {
        final List<String> held = new ArrayList<>();
        if (removed * 100 > spec.guards().maxClosedPercent() * state.rows()) {
            held.add(PullPlan.GUARD_MAX_CLOSED);
        }
        if (snapshot.records().isEmpty() && state.rows() > 0 && !spec.guards().allowEmpty()) {
            held.add(PullPlan.GUARD_ALLOW_EMPTY);
        }
        return held;
    }

    private static String digest(long generation, List<Change> changes, boolean empty, JsonMapper jsonMapper) {
        final byte[][] lines = new byte[changes.size()][];
        for (int i = 0; i < lines.length; i++) {
            final Change change = changes.get(i);
            lines[i] = jsonMapper.writeValueAsBytes(Arrays.asList(change.op().name(), change.key(), change.after(),
                    change.changedAt() == null ? null : change.changedAt().toEpochMilli(),
                    change.repaired().stream().map(Instant::toEpochMilli).toList()));
        }
        Arrays.sort(lines, Arrays::compare);
        try {
            final MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update((generation + (empty ? " empty\n" : "\n")).getBytes(StandardCharsets.UTF_8));
            for (final byte[] line : lines) {
                sha.update(line);
                sha.update((byte) '\n');
            }
            return "sha256:" + HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static Instant latest(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }
}
