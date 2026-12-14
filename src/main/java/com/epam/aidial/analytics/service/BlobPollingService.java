package com.epam.aidial.analytics.service;

import com.epam.aidial.analytics.blob.BlobClient;
import com.epam.aidial.analytics.blob.BlobListing;
import com.epam.aidial.analytics.clickhouse.UsageLogWriter;
import com.epam.aidial.analytics.configuration.PollProperties;
import com.epam.aidial.analytics.configuration.SyncProperties;
import com.epam.aidial.analytics.exception.ClickHouseStorageFullException;
import com.epam.aidial.analytics.observability.ClientSpanTracer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.context.Context;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Provider-agnostic near-real-time ingest path. On a short schedule it lists the active date-derived
 * prefix(es) — the current day, plus the previous day within a post-midnight grace window — via the
 * jclouds blob abstraction, and ingests every blob whose last-modified time is at or after a moving
 * watermark (less a configurable overlap) through {@link BlobIngestor}. Discovery uses only
 * {@link BlobClient#listWithMetadata(String)}; there is no dependency on any cloud-specific
 * notification service or externally provisioned infrastructure, so
 * the same path works on any jclouds-supported store.
 *
 * <p>Correctness does not depend on exactly-once discovery: the watermark is held in memory (reset to
 * {@code now − restart-lookback} on startup), the overlap re-considers recent blobs to absorb
 * out-of-order writes and clock skew, and any blob re-ingested as a result is collapsed by the target
 * table's {@code ReplacingMergeTree} engine on its full sort key ({@code project_id, deployment,
 * request_time, trace_id, core_span_id}) within a partition.
 * A short-lived seen-set avoids redundant re-reads within the overlap window, and the {@link IngestLedger}
 * — consulted for a candidate the seen-set does not hold, and written as each blob's rows are written —
 * keeps a restart's lookback, or a blob another path already ingested, from being written again. A failed
 * cycle leaves the watermark unchanged so the next cycle re-covers the same window.
 *
 * <p>To keep per-cycle listing cost from growing with the full day, {@code poll.listing-mode=band}
 * (the default) narrows each listing to a recent time slice ({@link #activePrefixes(Instant, Instant)}
 * / {@link BlobPrefixResolver}); the {@code day} fallback lists the whole active day. Within a cycle,
 * rows are batched across blobs through a single {@link RowBatchSink} rather than one insert per blob.
 *
 * <p><b>Workers.</b> A cycle ingests its candidates on up to {@code poll.workers} workers. The scheduler thread lists and
 * filters the candidates, then each worker takes blobs from a shared queue into a {@link RunSink} of its own, so a
 * record's rows — usage log and payload alike — always stay in one sink and keep its flush order. Workers return what
 * they did; the seen-set, the failure-recorded set and the watermark are touched only here, once every worker has
 * finished. With one worker there is no pool: the worker runs on the scheduler thread, exactly as the loop did before.
 *
 * <p><b>One insert at a time.</b> Every target-table insert of every worker holds one shared permit, so the poller's inserts
 * never overlap. The tables' version column {@code _ingested_at} is assigned by the server during the insert, and the
 * incremental readers (enrichment scans, Class-1 windows, aggregate refreshes) page on it behind a safety lag: two
 * overlapping inserts could commit out of version order, and a cursor that passed the later one would never return the
 * earlier one's rows. Parsing, mapping, the request-delta lookups and the ledger writes stay outside the permit.
 *
 * <p>Enabled by default (no infrastructure prerequisite); when {@code poll.enabled=false} the bean is
 * absent and ingestion proceeds solely via {@link DataSyncService}. Spring's scheduler never starts this
 * job while its previous cycle runs, and a cycle returns only after every worker has finished.
 */
@Service
@ConditionalOnProperty(prefix = "poll", name = "enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class BlobPollingService {

    private static final String BAND_LISTING_MODE = "band";

    private final BlobClient blobClient;
    private final BlobIngestor blobIngestor;
    private final UsageLogWriter usageLogWriter;
    private final SyncProperties syncProperties;
    private final PollProperties pollProperties;
    private final BlobPrefixResolver prefixResolver;
    private final MeterRegistry meterRegistry;
    private final ClientSpanTracer clientSpanTracer;
    private final IngestLedger ledger;
    private final IngestFailureService failures;

    private final Timer durationTimer;
    private final Timer insertWait;
    private final int workers;
    /** The workers' threads; {@code null} with one worker, which runs on the scheduler thread. */
    private final ExecutorService pool;
    /** Held around each target-table insert, so the poller's inserts never overlap (see the class note). */
    private final Semaphore insertPermit = new Semaphore(1, true);
    private final AtomicInteger busyWorkers = new AtomicInteger();
    /** Greatest last-modified time ingested so far; blobs at/after this (less overlap) are candidates. */
    private volatile Instant watermark;
    /** Names already ingested within the current overlap window, to avoid redundant re-reads. */
    private final Map<String, Instant> recentlyIngested = new HashMap<>();
    /**
     * Blobs whose failure this poller recorded within the overlap window → the failed version's last-modified time. A
     * blob is retried every cycle while it stays in the window, but its failure is recorded once per version, so the
     * poller's own retries do not use up {@code sync.retry.max-attempts} before the retry sweep's backoff begins.
     */
    private final Map<String, Instant> failureRecorded = new HashMap<>();

    public BlobPollingService(
            BlobClient blobClient,
            BlobIngestor blobIngestor,
            UsageLogWriter usageLogWriter,
            SyncProperties syncProperties,
            PollProperties pollProperties,
            BlobPrefixResolver prefixResolver,
            MeterRegistry meterRegistry,
            ClientSpanTracer clientSpanTracer,
            IngestLedger ledger,
            IngestFailureService failures) {
        this.blobClient = blobClient;
        this.blobIngestor = blobIngestor;
        this.usageLogWriter = usageLogWriter;
        this.syncProperties = syncProperties;
        this.pollProperties = pollProperties;
        this.prefixResolver = prefixResolver;
        this.meterRegistry = meterRegistry;
        this.clientSpanTracer = clientSpanTracer;
        this.ledger = ledger;
        this.failures = failures;
        this.watermark = Instant.now().minus(pollProperties.restartLookback());
        this.durationTimer = Timer.builder("poll.duration").register(meterRegistry);
        this.insertWait = Timer.builder("poll.insert.wait").register(meterRegistry);
        this.workers = pollProperties.workers();
        this.pool = workers > 1 ? Executors.newFixedThreadPool(workers, Thread.ofPlatform().name("poll-ingest-", 1).factory()) : null;
        Gauge.builder("poll.watermark.lag.seconds", this, BlobPollingService::watermarkLagSeconds)
                .register(meterRegistry);
        Gauge.builder("poll.workers", () -> workers).register(meterRegistry);
        Gauge.builder("poll.workers.busy", busyWorkers, AtomicInteger::get).register(meterRegistry);
    }

    /** Stops the workers' threads; a cycle still running fails, holding the watermark. */
    @PreDestroy
    void shutdown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    /** Scheduled entry point. Cadence is env-configurable via {@code poll.poll-cron}. */
    @Scheduled(cron = "${poll.poll-cron}")
    public void poll() {
        runOnce();
    }

    /**
     * Executes a single poll cycle: lists the active prefix(es), ingests blobs newer than the watermark
     * (less overlap) that have not already been ingested this window, then advances the watermark.
     *
     * <p>A failure to <em>list</em> (e.g. the store is unreachable) is fatal to the cycle: the watermark
     * is left unchanged so the next cycle re-covers the whole window. A failure to ingest a single blob
     * (e.g. a corrupt gzip) is <em>not</em> fatal: it is counted and skipped, the cycle continues with
     * the remaining blobs, and the watermark still advances — so one bad blob cannot wedge the poller.
     * The skipped blob is recorded in the failure ledger, stays eligible for retry within the overlap window,
     * and is otherwise recovered by the daily reconciliation run or the retry sweep.
     *
     * @return a summary of the cycle
     */
    PollSummary runOnce() {
        // One INTERNAL parent span per cycle so the CLIENT spans it triggers (blob list/get, ClickHouse
        // inserts) nest under a single trace instead of each becoming a disconnected root span.
        return clientSpanTracer.internalSpan("data-sync poll", Attributes.empty(), this::runCycle);
    }

    private PollSummary runCycle() {
        long startNanos = System.nanoTime();
        Instant now = Instant.now();
        Instant cutoff = watermark.minus(pollProperties.overlap());
        Instant maxSeen = watermark;
        long discovered = 0;
        long skippedByLedger = 0;
        long ingested = 0;
        long failed = 0;
        long rowsSkipped = 0;
        long rowsDropped = 0;
        boolean success = false;
        List<RunSink> sinks = List.of();
        // Blobs ingested this cycle are committed to the seen-set only after a successful final flush,
        // so a flush failure (writer down) holds the watermark AND leaves them re-ingestable next cycle.
        List<BlobListing> ingestedThisCycle = new ArrayList<>();
        // Blobs ClickHouse refused once their batch was split by blob, recorded in the failure ledger by the hand-over.
        // They stay in the seen-set like any blob read this cycle, so the overlap window does not refuse them again.
        List<RefusedBlob> refused = new ArrayList<>();
        List<Worker> crew = List.of();
        // Whether every worker of the read phase finished; until then the workers' lists may still be written.
        boolean joined = false;
        try {
            // The ledgers first, so a new primary skips every blob already recorded; a failed sync is a failed cycle.
            ledger.sync();
            List<String> prefixes = activePrefixes(now, cutoff);
            log.info("Poll cycle starting: mode={}, watermark={}, prefixes={}, workers={}",
                    pollProperties.listingMode(), watermark, prefixes, workers);
            List<BlobListing> candidates = new ArrayList<>();
            for (String prefix : prefixes) {
                // Read once per prefix, and only when a candidate gets past the seen-set: an idle cycle costs no read.
                Map<String, Instant> recorded = null;
                for (BlobListing listing : blobClient.listWithMetadata(prefix)) {
                    Instant lastModified = listing.lastModified();
                    if (lastModified.isBefore(cutoff)) {
                        continue;
                    }
                    if (lastModified.isAfter(maxSeen)) {
                        maxSeen = lastModified;
                    }
                    if (recentlyIngested.containsKey(listing.name())) {
                        continue;
                    }
                    if (recorded == null) {
                        recorded = ledger.recorded(prefix);
                    }
                    if (IngestLedger.isRecorded(recorded, listing)) {
                        // Ingested before — by an earlier process (a restart's lookback) or another path. Remember it
                        // so the rest of the overlap window does not consult the ledger for it again.
                        recentlyIngested.put(listing.name(), lastModified);
                        skippedByLedger++;
                        continue;
                    }
                    discovered++;
                    candidates.add(listing);
                }
            }
            // One sink per worker so rows batch across that worker's blobs (a cycle of many tiny blobs → a few inserts),
            // all built here, so a failed catalog read behind them is a failed cycle with its metrics recorded. Each blob
            // is recorded in the ledger as soon as its rows are all written (usually at the final flush).
            crew = newCrew(Math.max(1, Math.min(workers, candidates.size())));
            sinks = crew.stream().map(worker -> worker.sink).toList();
            runAll(crew, startWorkers(crew, new ConcurrentLinkedQueue<>(candidates)));
            // Every worker has finished: from here on only this thread reads or writes what they did.
            joined = true;
            for (Worker worker : crew) {
                ingested += worker.ingested.size();
                rowsSkipped += worker.rowsSkipped;
                rowsDropped += worker.rowsDropped;
                failed += worker.failed.size();
                ingestedThisCycle.addAll(worker.ingested);
            }
            if (pool != null && pool.isShutdown()) {
                // The service is stopping: the workers were interrupted, and the blobs that failed under them are not at fault.
                throw new IllegalStateException("Poll workers stopped: the service is shutting down");
            }
            for (Worker worker : crew) {
                if (worker.flushFailure != null) {
                    // A batch write, or the ledger write recording what it wrote, failed: the writer (ClickHouse) is
                    // unavailable. A cycle-level fault, not a single-blob one — the watermark holds.
                    throw worker.flushFailure;
                }
            }
            // The cycle's new blob failures, written in one append before the final flush. A blob that fails every cycle
            // is recorded once per version, so the poller's own retries do not use up the retry sweep's attempts; a
            // failure to record them fails the cycle so the watermark holds.
            List<IngestFailureEvent> blobFailures = new ArrayList<>();
            for (Worker worker : crew) {
                for (FailedBlob blob : worker.failed) {
                    if (!blob.listing().lastModified().equals(failureRecorded.get(blob.listing().name()))) {
                        blobFailures.add(failures.blobFailure(blob.listing(), IngestPath.POLL, blob.error()));
                    }
                }
            }
            failures.recordBlobFailures(blobFailures);
            blobFailures.forEach(event -> failureRecorded.put(event.subject(), event.blobLastModified()));
            // Final flush before advancing: if it throws, the watermark and seen-set stay put.
            finalFlush(crew);
            ingestedThisCycle.forEach(listing -> recentlyIngested.put(listing.name(), listing.lastModified()));
            watermark = maxSeen;
            pruneSeen();
            success = true;
        } catch (Exception ex) {
            // Same handling either way — the watermark holds and the cycle retries, which is what makes ingest
            // resume unattended once space returns — but a disk-full refusal is named so it is not read as a
            // transient blob/store hiccup.
            if (ClickHouseStorageFullException.isIn(ex)) {
                log.error("Poll cycle failed: ClickHouse is out of disk space; watermark held at {} ({})",
                        watermark, ex.getMessage(), ex);
            } else {
                log.error("Poll cycle failed; watermark held at {}: {}", watermark, ex.getMessage(), ex);
            }
        } finally {
            // Workers still running (the cycle was interrupted while they read) are not counted: their lists are not ours yet.
            List<RunSink> counted = joined ? sinks : List.of();
            if (joined) {
                crew.forEach(worker -> refused.addAll(worker.refused));
            }
            // A refused blob was read in full, so it was counted as ingested; it is a failed one.
            ingested -= refused.size();
            failed += refused.size();
            durationTimer.record(Duration.ofNanos(System.nanoTime() - startNanos));
            meterRegistry.counter("poll.cycles", "outcome", success ? "success" : "failure").increment();
            meterRegistry.counter("poll.blobs.discovered").increment(discovered);
            meterRegistry.counter("poll.blobs.skipped", "reason", "ledger").increment(skippedByLedger);
            meterRegistry.counter("poll.blobs.ingested").increment(ingested);
            meterRegistry.counter("poll.blobs.failed").increment(failed);
            // Sinks never built (the cycle failed before building them) inserted nothing.
            for (RunSink sink : counted) {
                sink.insertedByTable().forEach((table, count) ->
                        meterRegistry.counter("poll.rows.inserted", "table", table).increment(count));
            }
            meterRegistry.counter("poll.rows.skipped").increment(rowsSkipped);
            meterRegistry.counter("poll.rows.dropped").increment(rowsDropped);
        }

        long rowsInserted = joined ? sinks.stream().mapToLong(RunSink::totalInserted).sum() : 0;
        PollSummary summary = new PollSummary(discovered, skippedByLedger, ingested, failed, rowsInserted, rowsSkipped, rowsDropped, success);
        log.info("Poll cycle finished: {} (watermark={})", summary, watermark);
        return summary;
    }

    /** {@code count} workers, each with its own sink; their hand-overs collect the blobs ClickHouse refused, per worker. */
    private List<Worker> newCrew(int count) {
        List<Worker> crew = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            crew.add(new Worker());
        }
        List<RunSink> sinks = blobIngestor.newHandOverSinks(count, this::insert, syncProperties.batchSize(), syncProperties.maxBatchBytes(),
                index -> handOver -> {
                    failures.recordHandOver(handOver, IngestPath.POLL);
                    crew.get(index).refused.addAll(handOver.refused());
                });
        for (int i = 0; i < count; i++) {
            crew.get(i).sink = sinks.get(i);
        }
        return crew;
    }

    /** The workers' reads, each taking blobs from {@code queue} until it is empty or a worker's write failed. */
    private List<Supplier<Void>> startWorkers(List<Worker> crew, Queue<BlobListing> queue) {
        AtomicBoolean stop = new AtomicBoolean();
        return crew.stream().<Supplier<Void>>map(worker -> () -> {
            worker.ingestAll(queue, stop);
            return null;
        }).toList();
    }

    /** The final flush of every worker's sink, each handing over the blobs it writes; the first failure fails the cycle. */
    private void finalFlush(List<Worker> crew) throws Exception {
        runAll(crew, crew.stream().<Supplier<Void>>map(worker -> () -> {
            worker.sink.flush();
            return null;
        }).toList());
    }

    /**
     * Runs one task per worker and waits for all of them, even after one failed, so no worker still touches its sink once
     * this returns; then rethrows the first failure. With one worker the task runs here, on the scheduler thread.
     */
    private void runAll(List<Worker> crew, List<Supplier<Void>> tasks) throws Exception {
        if (pool == null || tasks.size() == 1) {
            tasks.getFirst().get();
            return;
        }
        List<Future<Void>> futures = new ArrayList<>(tasks.size());
        // The workers' blob and insert spans nest under this cycle's span, as they do on the scheduler thread.
        Context context = Context.current();
        for (Supplier<Void> task : tasks) {
            futures.add(pool.submit(context.wrap(task::get)));
        }
        Exception first = null;
        for (Future<Void> future : futures) {
            try {
                future.get();
            } catch (ExecutionException ex) {
                if (first == null) {
                    first = ex.getCause() instanceof Exception cause ? cause : ex;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                futures.forEach(pending -> pending.cancel(true));
                throw ex;
            }
        }
        if (first != null) {
            throw first;
        }
    }

    /** A target-table insert of any worker, holding the cycle's insert permit (see the class note). */
    private void insert(String table, List<Map<String, Object>> rows) {
        long waitStart = System.nanoTime();
        try {
            insertPermit.acquire();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to insert into " + table, ex);
        }
        insertWait.record(System.nanoTime() - waitStart, TimeUnit.NANOSECONDS);
        try {
            usageLogWriter.insert(table, rows);
        } finally {
            insertPermit.release();
        }
    }

    /** A blob whose ingest failed, and why. */
    private record FailedBlob(BlobListing listing, Exception error) {
    }

    /**
     * One worker of one cycle: its sink and what it did. Written by the one thread running it at a time — the worker's
     * read, then its final flush — and read by the scheduler thread only after that thread has finished.
     */
    private final class Worker {
        private RunSink sink;
        private final List<BlobListing> ingested = new ArrayList<>();
        private final List<FailedBlob> failed = new ArrayList<>();
        private final List<RefusedBlob> refused = new ArrayList<>();
        private long rowsSkipped;
        private long rowsDropped;
        private RowBatchSink.FlushException flushFailure;

        /**
         * Ingests blobs from {@code queue} until it is empty or some worker's write failed. A single bad blob is counted
         * and skipped, leaving it out of the seen-set so it is retried while it stays within the overlap window; past that
         * the reconciliation run and the retry sweep take it over. A failed write stops every worker after its current
         * blob: the cycle has failed, and the next one re-covers its window.
         */
        void ingestAll(Queue<BlobListing> queue, AtomicBoolean stop) {
            BlobListing listing;
            while (!stop.get() && (listing = queue.poll()) != null) {
                busyWorkers.incrementAndGet();
                try {
                    BlobIngestor.IngestResult result = blobIngestor.ingest(listing, sink);
                    ingested.add(listing);
                    rowsSkipped += result.rowsSkipped();
                    rowsDropped += result.rowsDropped();
                } catch (RowBatchSink.FlushException fe) {
                    flushFailure = fe;
                    stop.set(true);
                } catch (Exception ex) {
                    log.warn("Failed to ingest blob {}; skipping it this cycle: {}", listing.name(), ex.getMessage(), ex);
                    failed.add(new FailedBlob(listing, ex));
                } finally {
                    busyWorkers.decrementAndGet();
                }
            }
        }
    }

    /** Drops seen-set entries that have aged out of the overlap window so it cannot grow unbounded. */
    private void pruneSeen() {
        Instant keepFrom = watermark.minus(pollProperties.overlap());
        recentlyIngested.values().removeIf(lastModified -> lastModified.isBefore(keepFrom));
        failureRecorded.values().removeIf(lastModified -> lastModified.isBefore(keepFrom));
    }

    /**
     * The blob key prefixes to list this cycle.
     *
     * <p>In {@code band} mode (see {@link BlobPrefixResolver}) the poller lists only a recent time
     * slice: it asks the store for start epochs in {@code [cutoff − finalizationLag, now]}, so listing
     * cost does not grow with the full day. The slice reaches back by {@code finalizationLag} below the
     * cutoff because the key sorts by each blob's start time while selection uses its finalization
     * (last-modified) time — so this guarantees every blob with {@code lastModified ≥ cutoff} is still
     * listed; blobs lagging beyond it are left to the daily reconciliation run.
     *
     * <p>In the {@code day} fallback it lists the whole active day prefix, plus the previous day
     * within {@code previousDayGrace} of UTC midnight.
     */
    private List<String> activePrefixes(Instant now, Instant cutoff) {
        if (BAND_LISTING_MODE.equalsIgnoreCase(pollProperties.listingMode())) {
            Instant lowerBound = cutoff.minus(pollProperties.finalizationLag());
            // The width lives with the key layout it encodes, so the prefix example logged at startup and
            // the prefixes listed here cannot describe different slices.
            return prefixResolver.bandPrefixes(lowerBound, now, BlobPrefixResolver.BAND_WIDTH_SECONDS);
        }
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        List<String> prefixes = new ArrayList<>();
        prefixes.add(prefixResolver.dayPrefix(today));
        long secondsSinceMidnight = now.atZone(ZoneOffset.UTC).toLocalTime().toSecondOfDay();
        if (secondsSinceMidnight < pollProperties.previousDayGrace().getSeconds()) {
            prefixes.add(prefixResolver.dayPrefix(today.minusDays(1)));
        }
        return prefixes;
    }

    private double watermarkLagSeconds() {
        return Math.max(0, Instant.now().getEpochSecond() - watermark.getEpochSecond());
    }

    /** The current watermark; package-visible for tests. */
    Instant watermark() {
        return watermark;
    }

    /**
     * Summary of a single poll cycle.
     *
     * @param discovered   new blobs found newer than the watermark (less overlap) this cycle and selected for
     *                     ingestion; blobs the ledger records are not counted
     * @param skipped      candidate blobs not read because the ingest ledger records them
     * @param ingested     blobs successfully ingested this cycle
     * @param failed       blobs that failed to ingest this cycle (counted and skipped, not fatal)
     * @param rowsInserted rows inserted across all ingested blobs
     * @param rowsSkipped  malformed lines skipped across all ingested blobs
     * @param rowsDropped  records dropped for lacking a deduplication key across all ingested blobs
     * @param success      whether the cycle completed without a listing-level failure
     */
    public record PollSummary(
            long discovered,
            long skipped,
            long ingested,
            long failed,
            long rowsInserted,
            long rowsSkipped,
            long rowsDropped,
            boolean success) {
    }
}
