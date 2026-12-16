package com.epam.aidial.analytics.service;

import com.epam.aidial.analytics.blob.BlobListing;
import com.epam.aidial.analytics.exception.CauseChain;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Reads a run's blobs ahead on several threads while one thread ingests them, in their listed order, into one
 * {@link RunSink}. Each blob is read, parsed and mapped by one worker, which hands its records over in chunks; the
 * ingesting thread replays them into the sink through exactly the calls {@link BlobIngestor#ingest(BlobListing, RunSink)}
 * makes — {@code startBlob}, the rows record by record, then {@code finishBlob}, or {@code abandonBlob} when the read
 * failed — so batching, flush order, request-delta linking and the inserts see the same rows in the same order as with
 * one thread. Only reading, parsing and mapping run elsewhere.
 *
 * <p><b>Bounded.</b> At most {@code threads} blobs are read at a time, each on a thread of its own, and a worker holds
 * about {@code readAheadBytes} of lines ahead of the ingesting thread, rounded down to whole chunks of about
 * {@value #CHUNK_BYTES} bytes (each may run over by one record): {@link #queuedChunks(long)} handed over, plus one full
 * chunk waiting to be handed over. The memory held ahead is therefore bounded per thread, whatever the size of a blob.
 * A worker that has filled its budget waits, so the threads overlap only for the part of each blob that fits it: set
 * the budget near the decompressed size of a blob for full overlap.
 * The blob being ingested always has its worker running, so a worker waiting for room never holds up the one the
 * ingesting thread waits on.
 *
 * <p><b>Live.</b> The ingesting thread never waits on a worker that has ended: a worker that ends without handing over
 * how its read ended (an error while handing over, or a checked exception thrown past the compiler) fails its blob, or
 * the run for an {@link Error}, as the same failure would on one thread.
 *
 * <p><b>Resumed after a stall.</b> A worker that waited for room holds its blob's download open, half read, until the
 * ingesting thread catches up, and the store or the network may drop it meanwhile. When such a read then fails with an
 * {@link IOException} that a retry could get past (not a corrupt or unreadable stream), the worker opens the blob again
 * and hands over only the records after the last one it took, so the sink sees the same records once. A read that fails
 * again without getting further, or one that never waited, fails its blob as on one thread. Blobs are taken as unchanged
 * once listed, as the poller's ledgers do: an object rewritten between two opens would be read partly from each version.
 *
 * <p>Single use, by one ingesting thread; {@link #close()} stops every worker still running.
 */
@Slf4j
final class OrderedBlobReader implements AutoCloseable {

    /** About how many bytes of lines a chunk carries; a record longer than that is a chunk on its own. */
    static final int CHUNK_BYTES = 4 * 1024 * 1024;
    /** How often the ingesting thread checks that the worker it waits on is still running. */
    static final long LIVENESS_CHECK_MILLIS = 1000;
    /** The most times a worker opens its blob again after a read that stalled and then failed. */
    static final int MAX_RESUMES = 3;
    private final BlobIngestor ingestor;
    private final List<BlobListing> blobs;
    private final int threads;
    /** Chunks a worker may hand over before the ingesting thread takes them. */
    private final int queuedChunks;
    private final ExecutorService pool;
    /** The blobs started and not yet ingested, oldest first. */
    private final Deque<Lane> lanes = new ArrayDeque<>();
    /** The index in {@link #blobs} of the next blob to start. */
    private int nextToStart;
    private long waitNanos;

    OrderedBlobReader(BlobIngestor ingestor, List<BlobListing> blobs, int threads, long readAheadBytes) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be positive, was " + threads);
        }
        this.ingestor = ingestor;
        this.blobs = List.copyOf(blobs);
        this.threads = threads;
        this.queuedChunks = queuedChunks(readAheadBytes);
        this.pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().name("ingest-read-", 1).daemon().factory());
        startAhead();
    }

    /**
     * Ingests the next blob into {@code sink}, as {@link BlobIngestor#ingest(BlobListing, RunSink)} would.
     *
     * @param listing the next blob in the listed order; any other is a programming error
     * @throws IOException                 if the blob could not be read or decompressed
     * @throws RowBatchSink.FlushException if a batch flush, or recording the blobs it wrote, fails
     */
    BlobIngestor.IngestResult ingest(BlobListing listing, RunSink sink) throws IOException {
        Lane lane = lanes.pollFirst();
        if (lane == null || !lane.listing.equals(listing)) {
            throw new IllegalStateException("Blob " + listing.name() + " is not the next one read ahead");
        }
        startAhead();
        sink.startBlob(listing);
        try {
            while (true) {
                Part part = take(lane);
                switch (part) {
                    case Chunk chunk -> {
                        for (List<BlobIngestor.TargetRow> record : chunk.records()) {
                            for (BlobIngestor.TargetRow row : record) {
                                sink.add(row.table(), row.row(), row.estimatedBytes());
                            }
                        }
                    }
                    case Done done -> {
                        sink.finishBlob(done.result().skipped());
                        return done.result();
                    }
                    case Failed failed -> failed.rethrow();
                }
            }
        } catch (IOException | RuntimeException ex) {
            // As a sequential read that failed: the rows the blob buffered are not written with the next batch.
            lane.future.cancel(true);
            sink.abandonBlob();
            throw ex;
        }
    }

    /**
     * The chunks a worker may hand over for a read-ahead of {@code readAheadBytes}: the budget in chunks, less the one
     * being filled, and at least one.
     */
    static int queuedChunks(long readAheadBytes) {
        return (int) Math.max(1, Math.min(Integer.MAX_VALUE, readAheadBytes / CHUNK_BYTES - 1));
    }

    /** How long the ingesting thread has waited for records not read yet, in nanoseconds. */
    long waitNanos() {
        return waitNanos;
    }

    /** Stops every worker still running; a blob not ingested yet is simply not read on. */
    @Override
    public void close() {
        for (Lane lane : lanes) {
            lane.future.cancel(true);
        }
        lanes.clear();
        pool.shutdownNow();
    }

    /** Starts blobs until {@code threads} are read ahead of the ingesting thread or none is left. */
    private void startAhead() {
        while (lanes.size() < threads && nextToStart < blobs.size()) {
            BlobListing listing = blobs.get(nextToStart++);
            // The end of the read waits for room like a chunk, so the queue holds at most queuedChunks chunks.
            BlockingQueue<Part> parts = new ArrayBlockingQueue<>(queuedChunks);
            // The worker's blob and client spans nest under the run's span, as they do on the ingesting thread.
            Future<?> future = pool.submit(Context.current().wrap(() -> read(listing, parts)));
            lanes.addLast(new Lane(listing, parts, future));
        }
    }

    private Part take(Lane lane) {
        long start = System.nanoTime();
        try {
            while (true) {
                Part part = lane.parts.poll(LIVENESS_CHECK_MILLIS, TimeUnit.MILLISECONDS);
                if (part != null) {
                    return part;
                }
                if (lane.future.isDone()) {
                    // Whatever it handed over before it ended is taken first.
                    part = lane.parts.poll();
                    return part != null ? part : new Failed(workerEnded(lane));
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedRead("Interrupted while waiting to read " + lane.listing.name(), ex);
        } finally {
            waitNanos += System.nanoTime() - start;
        }
    }

    /** Why a worker that has ended handed over no end of its read: an error is raised as itself, anything else fails the blob. */
    private static Throwable workerEnded(Lane lane) {
        try {
            lane.future.get();
            return new IllegalStateException("The read of " + lane.listing.name() + " ended without handing over its end");
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            return cause instanceof Error || cause instanceof IOException || cause instanceof RuntimeException
                    ? cause : new IllegalStateException("The read of " + lane.listing.name() + " failed", cause);
        } catch (CancellationException | InterruptedException ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new IllegalStateException("The read of " + lane.listing.name() + " was cancelled", ex);
        }
    }

    /** A worker: reads one blob into chunks, then hands over how the read ended. */
    private void read(BlobListing listing, BlockingQueue<Part> parts) {
        ChunkBuilder chunk = new ChunkBuilder();
        Progress progress = new Progress();
        Part end;
        try {
            end = new Done(readResuming(listing, parts, chunk, progress));
        } catch (Stopped stopped) {
            return;
        } catch (IOException | RuntimeException ex) {
            end = new Failed(ex);
        } catch (Error error) {
            // Handed over too, or the ingesting thread would wait for this blob forever; raised there as it is raised when
            // one thread reads, it fails the run rather than the blob.
            end = new Failed(error);
        }
        try {
            // The records read before a failure reach the sink before it, as they do when one thread reads.
            if (!chunk.isEmpty()) {
                put(parts, chunk.take());
            }
            put(parts, end);
        } catch (Stopped stopped) {
            // The ingesting thread gave up on this blob or the run.
        }
    }

    /**
     * Reads the blob, opening it again after a read that waited for room and then failed with an {@link IOException}, as
     * long as each read gets further than the one before; every open hands over only the records after the last one taken.
     */
    private BlobIngestor.IngestResult readResuming(BlobListing listing, BlockingQueue<Part> parts, ChunkBuilder chunk, Progress progress)
            throws IOException {
        int resumes = 0;
        IOException earlier = null;
        while (true) {
            progress.waited = false;
            try {
                return ingestor.read(listing.name(), (line, bytes, rows) -> {
                    if (line <= progress.lastLine) {
                        return; // taken by an earlier open of the blob
                    }
                    progress.lastLine = line;
                    if (chunk.add(rows, bytes)) {
                        put(parts, chunk.take(), progress);
                    }
                });
            } catch (IOException ex) {
                if (earlier != null) {
                    ex.addSuppressed(earlier);
                }
                // A wait happens only in a hand-over after this open took a record past the last one, so an open that waited
                // also got further than the one before: a blob cut off at the same place fails after one extra open.
                if (!progress.waited || resumes >= MAX_RESUMES || !transientRead(ex)) {
                    throw ex;
                }
                earlier = ex;
                resumes++;
                log.warn("Reading {} ahead failed after it waited for the ingest to catch up; opening it again after line {} ({} of {}): {}",
                        listing.name(), progress.lastLine, resumes, MAX_RESUMES, ex.toString());
            }
        }
    }

    /**
     * Whether opening the blob again could get further: not for a stream no decoder can read or a corrupt one, which the
     * failure ledger records as deterministic, nor for a read stopped by an interrupt.
     */
    private static boolean transientRead(IOException ex) {
        return !Thread.currentThread().isInterrupted()
                && !CauseChain.anyMatch(ex, cause -> cause instanceof InterruptedIOException || cause instanceof ClosedByInterruptException)
                && IngestFailureClassifier.classifyBlob(ex) == IngestFailureReason.READ_ERROR;
    }

    private static void put(BlockingQueue<Part> parts, Part part) {
        put(parts, part, null);
    }

    /** Hands {@code part} over, waiting for room; {@code progress}, when given, records that it had to wait. */
    private static void put(BlockingQueue<Part> parts, Part part, Progress progress) {
        try {
            // The timed offer, unlike offer(e), throws if the thread is interrupted, so a cancelled worker stops at its next
            // hand-over even while its queue has room.
            if (!parts.offer(part, 0, TimeUnit.NANOSECONDS)) {
                if (progress != null) {
                    progress.waited = true;
                }
                parts.put(part);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Stopped();
        }
    }

    /** How far a worker has read its blob, across the opens of it. Used by the worker's thread only. */
    private static final class Progress {
        /** The line of the last record taken into a chunk; 0 before the first. */
        private long lastLine;
        /** Whether the current open of the blob has waited for room. */
        private boolean waited;
    }

    /** One blob being read: its worker and what the worker has handed over. */
    private record Lane(BlobListing listing, BlockingQueue<Part> parts, Future<?> future) {
    }

    /** What a worker hands over: chunks of records, then how its read ended. */
    private sealed interface Part permits Chunk, Done, Failed {
    }

    /** Consecutive records of the blob, each as the rows it makes in target order. */
    private record Chunk(List<List<BlobIngestor.TargetRow>> records) implements Part {
    }

    /** The read finished; every record has been handed over. */
    private record Done(BlobIngestor.IngestResult result) implements Part {
    }

    /** The read failed after the records handed over before it: an {@link IOException}, a runtime exception or an error. */
    private record Failed(Throwable error) implements Part {

        /** Raises the failure as the sequential read raises it. */
        void rethrow() throws IOException {
            switch (error) {
                case IOException io -> throw io;
                case RuntimeException runtime -> throw runtime;
                case Error fatal -> throw fatal;
                default -> throw new IllegalStateException(error);
            }
        }
    }

    /**
     * The ingesting thread was interrupted while it waited for a blob: the run is being stopped, which is no fault of the
     * blob, so its caller fails the run rather than record the blob as failed.
     */
    static final class InterruptedRead extends RuntimeException {
        InterruptedRead(String message, InterruptedException cause) {
            super(message, cause);
        }
    }

    /** The records of the chunk a worker is filling. */
    private static final class ChunkBuilder {
        private List<List<BlobIngestor.TargetRow>> records = new ArrayList<>();
        private long bytes;

        /** Adds a record; {@code true} once the chunk is full. */
        boolean add(List<BlobIngestor.TargetRow> record, int lineBytes) {
            records.add(record);
            bytes += lineBytes;
            return bytes >= CHUNK_BYTES;
        }

        boolean isEmpty() {
            return records.isEmpty();
        }

        /** The chunk so far, leaving this builder empty. */
        Chunk take() {
            Chunk chunk = new Chunk(records);
            records = new ArrayList<>();
            bytes = 0;
            return chunk;
        }
    }

    /** The worker was interrupted while handing over: the ingesting thread no longer wants its records. */
    private static final class Stopped extends RuntimeException {
        Stopped() {
            super(null, null, false, false);
        }
    }
}
