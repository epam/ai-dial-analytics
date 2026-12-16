package com.epam.aidial.analytics.configuration;

import com.epam.aidial.analytics.clickhouse.replication.StorageReadyGate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scheduled runs before the ClickHouse storage phase completes are skipped, and only the runs: a repeating schedule
 * keeps firing, so the job starts running as soon as the gate opens.
 */
class GatedTaskSchedulerTest {

    private final StorageReadyGate gate = new StorageReadyGate();
    private final GatedTaskScheduler scheduler = new GatedTaskScheduler(new StorageReadyTaskDecorator(gate));

    @AfterEach
    void shutdown() {
        scheduler.shutdown();
    }

    @Test
    void repeatingJobSkipsRunsUntilTheGateOpensThenRuns() throws Exception {
        scheduler.initialize();
        final AtomicInteger runs = new AtomicInteger();
        scheduler.scheduleWithFixedDelay(runs::incrementAndGet, Duration.ofMillis(10));

        Thread.sleep(150);
        assertThat(runs).hasValue(0);

        gate.open();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(runs.get()).isPositive());
    }

    @Test
    void cronStyleTriggerKeepsReschedulingWhileClosed() throws Exception {
        scheduler.initialize();
        final AtomicInteger runs = new AtomicInteger();
        scheduler.schedule(runs::incrementAndGet, context -> java.time.Instant.now().plusMillis(10));

        Thread.sleep(150);
        assertThat(runs).hasValue(0);

        gate.open();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(runs.get()).isPositive());
    }

    /** A cron job whose fire was skipped runs once when the gate opens; its next fire may be a day away. */
    @Test
    void skippedCronJobRunsOnceWhenTheGateOpens() throws Exception {
        scheduler.initialize();
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger fires = new AtomicInteger();
        // Fires a few times quickly, then not again for a day.
        scheduler.schedule(runs::incrementAndGet, context -> fires.incrementAndGet() <= 3
                ? java.time.Instant.now().plusMillis(10) : java.time.Instant.now().plus(Duration.ofDays(1)));

        await().atMost(Duration.ofSeconds(5)).until(() -> fires.get() > 3);
        assertThat(runs).hasValue(0);

        gate.open();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(runs.get()).isEqualTo(1));
        Thread.sleep(100);
        assertThat(runs).hasValue(1);
    }

    /**
     * A catch-up run that lasts past the job's next fires (a poll cycle draining a restart's lookback) never has a
     * second run of the job beside it: the fires that fall inside it are skipped, and the job runs again after.
     */
    @Test
    void catchUpRunNeverOverlapsTheJobsOwnFires() throws Exception {
        scheduler.setPoolSize(4);
        scheduler.initialize();
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();
        scheduler.schedule(() -> {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(runs.incrementAndGet() == 1 ? 300 : 5);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
        }, context -> java.time.Instant.now().plusMillis(10));

        Thread.sleep(100);
        assertThat(runs).hasValue(0);

        gate.open();
        await().atMost(Duration.ofSeconds(5)).until(() -> runs.get() >= 5);
        assertThat(mostAtOnce).hasValue(1);
    }

    @Test
    void exclusiveRunSkipsRunStartedWhileAnotherRuns() throws Exception {
        final CountDownLatch inside = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger runs = new AtomicInteger();
        final GatedTaskScheduler.ExclusiveRun exclusive = new GatedTaskScheduler.ExclusiveRun(() -> {
            runs.incrementAndGet();
            inside.countDown();
            try {
                release.await();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        final Thread first = new Thread(exclusive);
        first.start();
        inside.await();

        exclusive.run();
        assertThat(runs).hasValue(1);

        release.countDown();
        first.join();
        assertThat(exclusive.starts()).isEqualTo(1);
    }

    @Test
    void catchUpIsDroppedWhenFireRanTheJobAfterTheGateOpened() {
        final AtomicInteger runs = new AtomicInteger();
        final GatedTaskScheduler.ExclusiveRun exclusive = new GatedTaskScheduler.ExclusiveRun(runs::incrementAndGet);
        final long atOpen = exclusive.starts();

        exclusive.run(); // a fire after the gate opened
        exclusive.runUnlessStartedSince(atOpen);
        assertThat(runs).hasValue(1);

        exclusive.runUnlessStartedSince(exclusive.starts());
        assertThat(runs).hasValue(2);
    }
}
