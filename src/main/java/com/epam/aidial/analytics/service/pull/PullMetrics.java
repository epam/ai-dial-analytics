package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.service.pipeline.PipelineEntity;
import com.epam.aidial.analytics.service.pipeline.PipelineKind;
import com.epam.aidial.analytics.service.pipeline.PipelineRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * The metric series of {@code pull} pipelines. The staleness gauge measures from what PostgreSQL holds, read once a
 * minute by every instance, so it climbs when no snapshot arrives at all and is the same after a restart.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PullMetrics {

    public static final String STALENESS_GAUGE = "pull.staleness.seconds";
    public static final String RUNS_COUNTER = "pull.runs";
    public static final String REFUSALS_COUNTER = "pull.refusals";

    private final MeterRegistry meterRegistry;
    private final PipelineRepository pipelines;
    private final Map<String, AtomicLong> currentSince = new ConcurrentHashMap<>();

    /** Follows the registry: one gauge per enabled pipeline, and none for any other. */
    @Scheduled(fixedDelayString = "PT1M")
    public void refresh() {
        final List<PipelineEntity> enabled;
        try {
            enabled = pipelines.list(null, PipelineKind.PULL, true, null);
        } catch (RuntimeException ex) {
            log.warn("Could not read the pull pipelines for their staleness gauge ({}); it keeps climbing from the last read",
                    ex.getClass().getSimpleName());
            return;
        }
        enabled.forEach(pipeline -> gauge(pipeline.getName()).set(since(pipeline).toEpochMilli()));
        currentSince.keySet().retainAll(enabled.stream().map(PipelineEntity::getName).collect(Collectors.toSet()));
        meterRegistry.find(STALENESS_GAUGE).meters().stream()
                .filter(meter -> !currentSince.containsKey(meter.getId().getTag("pipeline"))).forEach(meterRegistry::remove);
    }

    public void recordRun(String pipeline, PullOutcome outcome) {
        meterRegistry.counter(RUNS_COUNTER, "pipeline", pipeline, "outcome", outcome.code()).increment();
    }

    /**
     * Counts a refused call.
     *
     * @param code the {@code ErrorView} code it is refused with
     */
    public void recordRefusal(String pipeline, String code) {
        meterRegistry.counter(REFUSALS_COUNTER, "pipeline", pipeline, "error", code).increment();
    }

    /** Drops the gauge of a disabled pipeline; its counters stay. */
    public void forgetStaleness(String pipeline) {
        currentSince.remove(pipeline);
        remove(STALENESS_GAUGE, pipeline);
    }

    /** Drops every series of a deleted pipeline. */
    public void forget(String pipeline) {
        forgetStaleness(pipeline);
        remove(RUNS_COUNTER, pipeline);
        remove(REFUSALS_COUNTER, pipeline);
    }

    private void remove(String meter, String pipeline) {
        meterRegistry.find(meter).tag("pipeline", pipeline).meters().forEach(meterRegistry::remove);
    }

    private static Instant since(PipelineEntity pipeline) {
        final Instant completed = pipeline.getLastCompletedAt();
        return completed == null || completed.isBefore(pipeline.getUpdatedAt()) ? pipeline.getUpdatedAt() : completed;
    }

    private AtomicLong gauge(String pipeline) {
        return currentSince.computeIfAbsent(pipeline, name -> {
            final AtomicLong since = new AtomicLong(System.currentTimeMillis());
            Gauge.builder(STALENESS_GAUGE, since, at -> Math.max(0d, (System.currentTimeMillis() - at.get()) / 1000d))
                    .description("Seconds since this pull pipeline's table was last known to match its source")
                    .baseUnit("seconds")
                    .tag("pipeline", name)
                    .register(meterRegistry);
            return since;
        });
    }
}
