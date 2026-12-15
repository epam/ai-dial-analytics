package com.epam.aidial.analytics.sync.delta;

import java.util.function.IntConsumer;

/**
 * Runs independent per-index tasks, possibly on several threads, and returns once every one has finished. The
 * request-delta encoder uses it for the steps that read or write one row only, so their result does not depend on how
 * the indices are spread over threads.
 */
@FunctionalInterface
public interface ParallelWork {

    /** Runs every index on the calling thread, in order. */
    ParallelWork SEQUENTIAL = (count, task) -> {
        for (int i = 0; i < count; i++) {
            task.accept(i);
        }
    };

    /**
     * Runs {@code task} once for each index in {@code [0, count)} and waits for all of them. The first failure is
     * rethrown once every task has finished, so no task still touches its row when this returns.
     */
    void forEach(int count, IntConsumer task);
}
