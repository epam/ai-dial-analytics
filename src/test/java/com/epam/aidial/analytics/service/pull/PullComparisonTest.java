package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.pull.PullPlan.Op;
import com.epam.aidial.analytics.service.pull.PullPlan.Write;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.epam.aidial.analytics.service.pull.PullTestData.JSON;
import static com.epam.aidial.analytics.service.pull.PullTestData.spec;
import static com.epam.aidial.analytics.service.pull.PullTestData.target;
import static org.assertj.core.api.Assertions.assertThat;

/** From "What counts as a change" to "Guards hold a suspicious change" of the {@code pull-pipeline} capability. */
class PullComparisonTest {

    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");
    private static final Instant EDIT = Instant.parse("2026-12-20T10:00:00Z");
    private static final Instant WRITTEN = Instant.parse("2026-12-20T10:05:00Z");
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");

    private final Map<List<Object>, PullSnapshot.Entry> records = new LinkedHashMap<>();
    private final Map<List<Object>, List<PullState.Row>> current = new HashMap<>();
    private final Map<List<Object>, PullState.Closed> closed = new HashMap<>();
    private Instant asOf = NOW.minusSeconds(60);

    private static List<Object> values(String id, String amount, Instant edited) {
        return Arrays.asList(id, amount, edited == null ? null : PullValues.storedTime(edited));
    }

    private void seen(String id, String amount, Instant edited) {
        records.put(List.of(id), new PullSnapshot.Entry(values(id, amount, edited), edited));
    }

    private void open(String id, String amount, Instant from, Instant written) {
        current.computeIfAbsent(List.of(id), k -> new ArrayList<>())
                .add(new PullState.Row(values(id, amount, null), from, "source", written));
    }

    private PullPlan plan(PullSpec spec, long generation, Instant now) {
        final long rows = current.values().stream().mapToLong(List::size).sum();
        return PullComparison.plan(spec, generation, target(spec.keepsHistory()), new PullSnapshot(asOf, records),
                new PullState(rows, current, closed), now, JSON);
    }

    private PullPlan history() {
        return plan(spec(true, true, null, null), 1, NOW);
    }

    private static Write write(PullPlan plan, int change, int write) {
        return plan.changes().get(change).writes().get(write);
    }

    @Test
    void firstRunGoesBackToTheLastEdit() {
        seen("a", "200", EDIT);
        seen("b", "200", null);
        seen("c", "200", NOW.plusSeconds(1));
        final PullPlan plan = history();
        assertThat(write(plan, 0, 0)).isEqualTo(new Write(values("a", "200", EDIT), EDIT, null, "source"));
        assertThat(write(plan, 1, 0)).isEqualTo(new Write(values("b", "200", null), NOW, null, "observed"));
        assertThat(write(plan, 2, 0).validFrom()).isEqualTo(NOW);
        assertThat(plan.counts()).isEqualTo(new PullPlan.Counts(3, 0, 3, 0, 0, 0));
    }

    @Test
    void editClosesTheOpenVersionWhereTheNewOneStarts() {
        open("a", "200", START, START);
        seen("a", "300", EDIT);
        final PullPlan plan = history();
        assertThat(plan.changes()).singleElement().satisfies(change -> {
            assertThat(change.op()).isEqualTo(Op.CHANGE);
            assertThat(change.writes()).containsExactly(new Write(values("a", "200", null), START, EDIT, "source"),
                    new Write(values("a", "300", EDIT), EDIT, null, "source"));
        });
        assertThat(plan.rowsToWrite()).isEqualTo(2);
    }

    @Test
    void onlyTheEditTimeMovedIsNoChange() {
        open("a", "200", START, START);
        seen("a", "200", EDIT);
        assertThat(history().needsConfirmation()).isFalse();
    }

    @Test
    void removedRecordClosesAtTheRun() {
        open("a", "200", START, START);
        open("b", "200", START, START);
        seen("b", "200", null);
        final PullPlan plan = history();
        assertThat(plan.changes().getFirst().op()).isEqualTo(Op.REMOVE);
        assertThat(write(plan, 0, 0)).isEqualTo(new Write(values("a", "200", null), START, NOW, "source"));
        assertThat(plan.counts().removed()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({
            // edited, expected start, origin: the closed version ran from START to EDIT
            "2026-12-21T00:00:00Z, 2026-12-21T00:00:00Z, source",
            "2026-12-20T10:00:00Z, 2026-12-20T10:00:00Z, source",
            "2026-12-19T00:00:00Z, 2026-12-23T10:00:00Z, observed"})
    void recreatedRecordStartsAfterItsLastVersion(Instant edited, Instant start, String origin) {
        closed.put(List.of("a"), new PullState.Closed(START, EDIT, WRITTEN));
        seen("a", "200", edited);
        final PullPlan plan = history();
        assertThat(plan.counts().added()).isEqualTo(1);
        assertThat(write(plan, 0, 0).validFrom()).isEqualTo(start);
        assertThat(write(plan, 0, 0).validFromSource()).isEqualTo(origin);
    }

    @Test
    void newVersionNeverTakesTheKeyOfOneWithoutLength() {
        closed.put(List.of("a"), new PullState.Closed(NOW, NOW, WRITTEN));
        seen("a", "200", NOW);
        assertThat(write(history(), 0, 0).validFrom()).isEqualTo(NOW.plusMillis(1));
    }

    @Test
    void surplusOpenVersionsAreClosedWhereTheNextStarts() {
        open("a", "100", START, START);
        open("a", "200", EDIT, WRITTEN);
        seen("a", "200", null);
        final PullPlan plan = history();
        assertThat(plan.counts().changed()).isEqualTo(1);
        assertThat(plan.changes().getFirst().writes()).containsExactly(new Write(values("a", "100", null), START, EDIT, "source"));
        records.clear();
        seen("a", "300", null);
        assertThat(history().changes().getFirst().writes()).hasSize(3);
        // A stale view defers its own change and still repairs.
        asOf = WRITTEN.minusSeconds(1);
        assertThat(history().counts()).isEqualTo(new PullPlan.Counts(1, 2, 0, 1, 0, 1));
        records.clear();
        assertThat(history().counts()).isEqualTo(new PullPlan.Counts(0, 2, 0, 1, 0, 1));
    }

    @Test
    void olderViewIsDeferred() {
        open("a", "300", EDIT, WRITTEN);
        open("new", "1", EDIT, WRITTEN);
        closed.put(List.of("gone"), new PullState.Closed(START, EDIT, WRITTEN));
        seen("a", "200", START);
        seen("gone", "1", START);
        asOf = WRITTEN;
        final PullPlan stale = history();
        assertThat(stale.needsConfirmation()).isFalse();
        assertThat(stale.counts()).isEqualTo(new PullPlan.Counts(2, 2, 0, 0, 0, 3));

        asOf = WRITTEN.plusSeconds(1);
        final PullPlan restored = history();
        assertThat(restored.counts()).isEqualTo(new PullPlan.Counts(2, 2, 1, 1, 1, 0));
        assertThat(write(restored, 0, 1)).isEqualTo(new Write(values("a", "200", START), NOW, null, "observed"));
        asOf = null;
        assertThat(history().counts().deferred()).as("without as_of nothing is deferred").isZero();
    }

    @Test
    void laterEditIsTakenFromAnOlderSnapshot() {
        open("a", "300", EDIT, WRITTEN);
        seen("a", "400", EDIT.plusSeconds(60));
        asOf = WRITTEN.minusSeconds(60);
        assertThat(history().counts().changed()).isEqualTo(1);
    }

    @Test
    void latestReplacesAndNeverRemoves() {
        final PullSpec latest = spec(false, true, null, null);
        current.put(List.of("w1"), List.of(new PullState.Row(values("w1", "1", null), null, null, WRITTEN)));
        current.put(List.of("w2"), List.of(new PullState.Row(values("w2", "1", null), null, null, WRITTEN)));
        seen("w2", "2", null);
        seen("w3", "1", null);
        final PullPlan plan = plan(latest, 1, NOW);
        assertThat(plan.counts()).isEqualTo(new PullPlan.Counts(2, 2, 1, 1, 0, 0));
        assertThat(write(plan, 0, 0)).isEqualTo(new Write(values("w2", "2", null), null, null, null));
        asOf = WRITTEN;
        assertThat(plan(latest, 1, NOW).counts()).isEqualTo(new PullPlan.Counts(2, 2, 1, 0, 0, 1));
    }

    @Test
    void digestIgnoresOrderAndClockAndCoversEverythingElse() {
        final PullSpec spec = spec(true, true, null, null);
        open("a", "200", START, START);
        open("b", "200", START, START);
        seen("a", "300", null);
        seen("b", "300", EDIT);
        final String digest = plan(spec, 1, NOW).digest();
        assertThat(digest).matches("sha256:[0-9a-f]{64}");

        final List<Map.Entry<List<Object>, PullSnapshot.Entry>> reversed = new ArrayList<>(records.entrySet());
        Collections.reverse(reversed);
        records.clear();
        reversed.forEach(entry -> records.put(entry.getKey(), entry.getValue()));
        assertThat(plan(spec, 1, NOW.plusSeconds(90)).digest()).isEqualTo(digest);

        assertThat(plan(spec, 2, NOW).digest()).as("generation").isNotEqualTo(digest);
        seen("a", "301", null);
        assertThat(plan(spec, 1, NOW).digest()).as("value").isNotEqualTo(digest);
        seen("a", "300", EDIT);
        assertThat(plan(spec, 1, NOW).digest()).as("edit time").isNotEqualTo(digest);
    }

    @ParameterizedTest
    @CsvSource({"20, false", "21, true"})
    void removalGuardIsStrictlyMoreThanThePercentage(int missing, boolean held) {
        for (int i = 0; i < 100; i++) {
            open("k" + i, "1", START, START);
            if (i >= missing) {
                seen("k" + i, "1", null);
            }
        }
        assertThat(history().heldBy()).isEqualTo(held ? List.of("max_closed_percent") : List.of());
    }

    @Test
    void emptySnapshotIsHeldOverRowsAndUnchangedOverNone() {
        assertThat(history().needsConfirmation()).isFalse();
        assertThat(history().heldBy()).isEmpty();
        current.put(List.of("w1"), List.of(new PullState.Row(values("w1", "1", null), null, null, WRITTEN)));
        final PullPlan latest = plan(spec(false, true, null, null), 1, NOW);
        assertThat(latest.needsConfirmation()).isTrue();
        assertThat(latest.heldBy()).containsExactly("allow_empty");
        assertThat(plan(spec(false, true, null, true), 1, NOW).needsConfirmation()).isFalse();
    }
}
