package com.epam.aidial.analytics.service.pull;

import java.time.Instant;

/**
 * The answer to one snapshot.
 *
 * @param target              the resolved target, for rendering a dry run's values
 * @param plan                what was compared and decided
 * @param runId               the run record's id, or {@code null} when none was written
 * @param confirmAfterSeconds the declared wait before the confirming fetch
 */
public record PullRun(PullOutcome outcome, PullTarget target, PullPlan plan, Instant asOf, String runId, long confirmAfterSeconds) {

    public long rowsWritten() {
        return outcome == PullOutcome.APPLIED ? plan.rowsToWrite() : 0;
    }
}
