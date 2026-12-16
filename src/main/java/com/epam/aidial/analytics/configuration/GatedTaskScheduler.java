package com.epam.aidial.analytics.configuration;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link ThreadPoolTaskScheduler} that decorates each scheduled <em>task</em> with {@link StorageReadyTaskDecorator}.
 *
 * <p>Not {@link ThreadPoolTaskScheduler#setTaskDecorator}: that decorator wraps the executor's scheduled future, whose
 * {@code run()} also re-arms a repeating or cron task, so a decorator that skips the call would stop the job for good.
 * Wrapping the user task at scheduling time skips only the run.
 *
 * <p>A trigger-scheduled (cron) job whose fire was skipped runs once on this pool when the gate opens: its next fire
 * may be hours away (the daily data-sync), so skipping it would silently drop that run. Fixed-delay and fixed-rate
 * jobs fire again shortly and need no catch-up.
 *
 * <p>The catch-up never overlaps the job's own fires. Spring never overlaps a cron job with itself — it arms the next
 * fire only once a run has ended — but the catch-up runs beside that schedule, so a run long enough to reach the next
 * fire (a poll cycle draining a restart's lookback) would otherwise have a second run of the same job start beside it,
 * sharing its state. Every run of a cron job, fired or caught up, goes through one {@link ExclusiveRun}: a run that
 * would start while another is running is skipped, as Spring skips a fire that falls inside a run, and a catch-up is
 * dropped when a fire already ran the job after the gate opened.
 */
@Slf4j
final class GatedTaskScheduler extends ThreadPoolTaskScheduler {

    private final StorageReadyTaskDecorator gate;

    GatedTaskScheduler(StorageReadyTaskDecorator gate) {
        this.gate = gate;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
        final AtomicBoolean catchUpPending = new AtomicBoolean();
        final ExclusiveRun exclusive = new ExclusiveRun(task);
        final Runnable gated = gate.decorate(exclusive, () -> {
            if (catchUpPending.compareAndSet(false, true)) {
                gate.gate().whenOpen(() -> {
                    // Counted when the gate opens: a fire that starts the job from here on makes the catch-up redundant.
                    final long startsAtOpen = exclusive.starts();
                    catchUp(() -> exclusive.runUnlessStartedSince(startsAtOpen));
                });
            }
        });
        return super.schedule(gated, trigger);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
        return super.schedule(gate.decorate(task), startTime);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
        return super.scheduleAtFixedRate(gate.decorate(task), startTime, period);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
        return super.scheduleAtFixedRate(gate.decorate(task), period);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
        return super.scheduleWithFixedDelay(gate.decorate(task), startTime, delay);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
        return super.scheduleWithFixedDelay(gate.decorate(task), delay);
    }

    /** Runs a skipped cron job once on this pool; never on the thread opening the gate, and never throwing into it. */
    private void catchUp(Runnable task) {
        try {
            execute(task);
        } catch (RuntimeException ex) {
            log.warn("Could not run a scheduled job skipped during the ClickHouse storage phase: {}", ex.getMessage());
        }
    }

    /** Runs a cron job at most once at a time, whichever path — its trigger or the catch-up — starts the run. */
    static final class ExclusiveRun implements Runnable {

        private final Runnable task;
        private final AtomicBoolean running = new AtomicBoolean();
        private final AtomicLong starts = new AtomicLong();

        ExclusiveRun(Runnable task) {
            this.task = task;
        }

        @Override
        public void run() {
            if (!running.compareAndSet(false, true)) {
                log.debug("Scheduled run skipped: the previous run of the job has not finished");
                return;
            }
            try {
                starts.incrementAndGet();
                task.run();
            } finally {
                running.set(false);
            }
        }

        /** How many runs have started so far. */
        long starts() {
            return starts.get();
        }

        /** Runs the job unless a run has started since {@link #starts()} returned {@code before}. */
        void runUnlessStartedSince(long before) {
            if (starts.get() != before) {
                log.debug("Catch-up run skipped: the job already ran after the ClickHouse storage phase completed");
                return;
            }
            run();
        }
    }
}
