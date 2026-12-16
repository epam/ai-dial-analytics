package com.epam.aidial.analytics.configuration;

import com.epam.aidial.analytics.sync.delta.ParallelWork;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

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
 *
 * <p>{@code sync.ingest-read-ahead-bytes} bounds, approximately, how much each reading thread holds ahead of the
 * ingesting thread, counted in decompressed line bytes; the mapped rows held are of that order. A blob larger than that
 * is mostly read by its own thread while it is ingested, so the threads overlap only while each blob fits the budget.
 */
@Component
public class IngestParallelism implements ParallelWork {

    /** The fewest threads: everything on the caller's thread. */
    public static final int MIN_THREADS = 1;
    /** The most threads. */
    public static final int MAX_THREADS = 32;
    /**
     * The default read-ahead per reading thread: a whole blob of a producer that batches 64 MB, and of one that writes a
     * blob per second at tens of MB/s. A thread holds no more than its blob, so smaller blobs cost no more than before.
     */
    public static final long DEFAULT_READ_AHEAD_BYTES = 64L * 1024 * 1024;
    /** The smallest read-ahead: two chunks, one handed over and one being filled. */
    public static final long MIN_READ_AHEAD_BYTES = 8L * 1024 * 1024;
    /** The largest read-ahead. */
    public static final long MAX_READ_AHEAD_BYTES = 1024L * 1024 * 1024;

    private final int threads;
    private final long readAheadBytes;
    /** {@code null} with one thread. */
    private final ExecutorService pool;

    @Autowired
    public IngestParallelism(@Value("${sync.ingest-threads:1}") int threads,
                             @Value("${sync.ingest-read-ahead-bytes:64MB}") DataSize readAhead) {
        if (threads < MIN_THREADS || threads > MAX_THREADS) {
            throw new IllegalArgumentException("sync.ingest-threads must be between " + MIN_THREADS + " and " + MAX_THREADS + ", was " + threads);
        }
        // An empty value converts to null.
        long bytes = readAhead == null ? -1 : readAhead.toBytes();
        if (bytes < MIN_READ_AHEAD_BYTES || bytes > MAX_READ_AHEAD_BYTES) {
            throw new IllegalArgumentException("sync.ingest-read-ahead-bytes must be between 8MB and 1GB, was "
                    + (readAhead == null ? "empty" : readAhead.toBytes() + " bytes"));
        }
        this.threads = threads;
        this.readAheadBytes = bytes;
        this.pool = threads > 1 ? Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("ingest-cpu-", 1).daemon().factory()) : null;
    }

    /** {@code threads} threads with the default read-ahead. For tests and for callers built outside Spring. */
    public IngestParallelism(int threads) {
        this(threads, DataSize.ofBytes(DEFAULT_READ_AHEAD_BYTES));
    }

    /** One thread: no pool. For tests and for callers built outside Spring. */
    public static IngestParallelism sequential() {
        return new IngestParallelism(MIN_THREADS);
    }

    public int threads() {
        return threads;
    }

    /** The bytes of lines each reading thread may hold ahead of the ingesting thread. */
    public long readAheadBytes() {
        return readAheadBytes;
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
