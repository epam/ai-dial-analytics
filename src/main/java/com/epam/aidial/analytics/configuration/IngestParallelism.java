package com.epam.aidial.analytics.configuration;

import com.epam.aidial.analytics.sync.delta.ParallelWork;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;

/**
 * How many threads ingest spreads its CPU work over ({@code sync.ingest-threads}): reading and parsing the blobs of a
 * poll cycle, and the per-row steps of the request-delta stage. Every ordered step — batching, flush order, parent
 * resolution, the inserts and the ledgers — stays on the one thread that drives the run, so the rows written are the same
 * whatever the setting. With one thread (the default) there is no pool and everything runs on the caller's thread.
 *
 * <p>The pool runs only tasks that never block on each other: per-row steps here, and blob reads on a pool of each
 * poll cycle's own ({@code OrderedBlobReader}).
 */
@Component
public class IngestParallelism implements ParallelWork {

    /** The fewest threads: everything on the caller's thread. */
    public static final int MIN_THREADS = 1;
    /** The most threads. */
    public static final int MAX_THREADS = 32;

    private final int threads;
    /** {@code null} with one thread. */
    private final ExecutorService pool;

    public IngestParallelism(@Value("${sync.ingest-threads:1}") int threads) {
        if (threads < MIN_THREADS || threads > MAX_THREADS) {
            throw new IllegalArgumentException("sync.ingest-threads must be between " + MIN_THREADS + " and " + MAX_THREADS + ", was " + threads);
        }
        this.threads = threads;
        this.pool = threads > 1 ? Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("ingest-cpu-", 1).daemon().factory()) : null;
    }

    /** One thread: no pool. For tests and for callers built outside Spring. */
    public static IngestParallelism sequential() {
        return new IngestParallelism(MIN_THREADS);
    }

    public int threads() {
        return threads;
    }

    /**
     * Splits {@code [0, count)} into at most {@link #threads()} contiguous slices, one task each, and waits for all of
     * them; the first failure is rethrown after every slice has finished. Runs inline with one thread or one index.
     */
    @Override
    public void forEach(int count, IntConsumer task) {
        if (pool == null || count <= 1) {
            SEQUENTIAL.forEach(count, task);
            return;
        }
        int slices = Math.min(threads, count);
        List<Future<?>> futures = new ArrayList<>(slices);
        for (int s = 0; s < slices; s++) {
            int from = (int) ((long) count * s / slices);
            int to = (int) ((long) count * (s + 1) / slices);
            futures.add(pool.submit(() -> {
                for (int i = from; i < to; i++) {
                    task.accept(i);
                }
            }));
        }
        Throwable first = null;
        boolean interrupted = false;
        for (Future<?> future : futures) {
            while (true) {
                try {
                    future.get();
                    break;
                } catch (InterruptedException ex) {
                    // Every slice is still waited for, so none is left touching its rows; the interrupt is restored after.
                    interrupted = true;
                } catch (ExecutionException ex) {
                    if (first == null) {
                        first = ex.getCause();
                    }
                    break;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (first instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (first instanceof Error error) {
            throw error;
        }
        if (first != null) {
            throw new IllegalStateException(first);
        }
    }

    @PreDestroy
    public void shutdown() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }
}
