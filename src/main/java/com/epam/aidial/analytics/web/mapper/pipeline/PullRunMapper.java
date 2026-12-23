package com.epam.aidial.analytics.web.mapper.pipeline;

import com.epam.aidial.analytics.service.pull.PullOutcome;
import com.epam.aidial.analytics.service.pull.PullPlan;
import com.epam.aidial.analytics.service.pull.PullRun;
import com.epam.aidial.analytics.service.pull.PullTarget;
import com.epam.aidial.analytics.service.pull.PullValues;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.ChangeDto;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.CountsDto;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.SnapshotPreviewResponse;
import com.epam.aidial.analytics.web.dto.pull.SnapshotResponses.SnapshotResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** Renders the answer to a snapshot. Only the dry run carries values, and only those the caller may read. */
@Component
@RequiredArgsConstructor
public class PullRunMapper {

    private static final int MAX_CHANGES = 100;

    private final SensitiveColumnAccess access;

    public SnapshotResponse toResponse(PullRun run) {
        final PullOutcome outcome = run.outcome();
        final boolean carriesDigest = outcome == PullOutcome.PENDING || outcome == PullOutcome.APPLIED || outcome == PullOutcome.HELD;
        return new SnapshotResponse(outcome.code(), carriesDigest ? run.plan().digest() : null,
                outcome == PullOutcome.PENDING ? run.confirmAfterSeconds() : null, run.asOf(), counts(run.plan()),
                run.rowsWritten(), outcome == PullOutcome.HELD ? run.plan().heldBy() : null, run.runId());
    }

    public SnapshotPreviewResponse toPreviewResponse(PullRun run) {
        final PullTarget target = run.target();
        final boolean cleared = access.mayReadSensitive(target.table());
        final ColumnVisibility visibility = access.visibleColumns(target.table());
        final Set<String> hidden = new LinkedHashSet<>();
        final List<ChangeDto> changes = new ArrayList<>();
        for (final PullPlan.Change change : run.plan().changes().stream().limit(MAX_CHANGES).toList()) {
            changes.add(change(target, change, column -> {
                final boolean shown = visibility.allows(column.name()) && (cleared || !column.mapping().isSensitive());
                if (!shown) {
                    hidden.add(column.name());
                }
                return shown;
            }));
        }
        return new SnapshotPreviewResponse(run.outcome().code(),
                run.outcome() == PullOutcome.UNCHANGED ? null : run.plan().digest(), run.asOf(), counts(run.plan()),
                run.outcome() == PullOutcome.HELD ? run.plan().heldBy() : null, changes,
                hidden.isEmpty() ? null : List.copyOf(hidden));
    }

    private static ChangeDto change(PullTarget target, PullPlan.Change change, Predicate<PullTarget.Column> shown) {
        final Map<String, Object> key = new LinkedHashMap<>();
        for (int i = 0; i < target.key().size(); i++) {
            put(key, target.key().get(i), change.key().get(i), shown);
        }
        final Map<String, Object> before = change.before() == null ? null : new LinkedHashMap<>();
        final Map<String, Object> after = change.after() == null ? null : new LinkedHashMap<>();
        for (int i = 0; i < target.columns().size(); i++) {
            final PullTarget.Column column = target.columns().get(i);
            final Object stored = before == null ? null : change.before().get(i);
            final Object seen = after == null ? null : change.after().get(i);
            if (target.key().contains(column) || before != null && after != null && Objects.equals(stored, seen)) {
                continue;
            }
            if (before != null) {
                put(before, column, stored, shown);
            }
            if (after != null) {
                put(after, column, seen, shown);
            }
        }
        return new ChangeDto(change.op().name().toLowerCase(Locale.ROOT), key, before, after);
    }

    private static void put(Map<String, Object> into, PullTarget.Column column, Object value,
            Predicate<PullTarget.Column> shown) {
        if (shown.test(column)) {
            into.put(column.name(), PullValues.display(column.mapping(), value));
        }
    }

    private static CountsDto counts(PullPlan plan) {
        final PullPlan.Counts counts = plan.counts();
        return new CountsDto(counts.records(), counts.open(), counts.added(), counts.changed(), counts.removed(), counts.deferred());
    }
}
