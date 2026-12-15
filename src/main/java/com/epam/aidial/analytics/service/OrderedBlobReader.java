package com.epam.aidial.analytics.service;

import com.epam.aidial.analytics.blob.BlobListing;
import io.opentelemetry.context.Context;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Reads a run's blobs ahead on several threads while one thread ingests them, in their listed order, into one
 * {@link RunSink}. Each blob is read, parsed and mapped by one worker, which hands its records over in chunks; the
 * ingesting thread replays them into the sink through exactly the calls {@link BlobIngestor#ingest(BlobListing, RunSink)}
 * makes — {@code startBlob}, the rows record by record, then {@code finishBlob}, or {@code abandonBlob} when the read
 * failed — so batching, flush order, request-delta linking and the inserts see the same rows in the same order as with
 * one thread. Only reading, parsing and mapping run elsewhere.
 *
 * <p><b>Bounded.</b> At most {@code threads} blobs are read at a time, each on a thread of its own, and a worker holds at
 * most {@value #QUEUED_CHUNKS} handed-over chunks of about {@value #CHUNK_BYTES} bytes of lines, plus the one it is
 * filling, ahead of the ingesting thread, so the memory held ahead is a few chunks per thread, whatever the size of a
 * blob. The blob being ingested always has its
 * worker running, so a worker waiting for room never holds up the one the ingesting thread waits on.
 *
 * <p>Single use, by one ingesting thread; {@link #close()} stops every worker still running.
 */
final class OrderedBlobReader implements AutoCloseable {

    /** About how many bytes of lines a chunk carries; a record longer than that is a chunk on its own. */
    static final int CHUNK_BYTES = 4 * 1024 * 1024;
    /** Chunks a worker may hand over before the ingesting thread takes them. */
    static final int QUEUED_CHUNKS = 2;

    private final BlobIngestor ingestor;
    private final List<BlobListing> blobs;
    private final int threads;
    private final ExecutorService pool;
    /** The blobs started and not yet ingested, oldest first. */
    private final Deque<Lane> lanes = new ArrayDeque<>();
    /** The index in {@link #blobs} of the next blob to start. */
    private int nextToStart;
    private long waitNanos;

    OrderedBlobReader(BlobIngestor ingestor, List<BlobListing> blobs, int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be positive, was " + threads);
        }
        this.ingestor = ingestor;
        this.blobs = List.copyOf(blobs);
        this.threads = threads;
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
            // The end of the read waits for room like a chunk, so the queue holds at most QUEUED_CHUNKS chunks.
            BlockingQueue<Part> parts = new ArrayBlockingQueue<>(QUEUED_CHUNKS);
            // The worker's blob and client spans nest under the run's span, as they do on the ingesting thread.
            Future<?> future = pool.submit(Context.current().wrap(() -> read(listing, parts)));
            lanes.addLast(new Lane(listing, parts, future));
        }
    }

    private Part take(Lane lane) {
        long start = System.nanoTime();
        try {
            return lane.parts.take();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedRead("Interrupted while waiting to read " + lane.listing.name(), ex);
        } finally {
            waitNanos += System.nanoTime() - start;
        }
    }

    /** A worker: reads one blob into chunks, then hands over how the read ended. */
    private void read(BlobListing listing, BlockingQueue<Part> parts) {
        ChunkBuilder chunk = new ChunkBuilder();
        Part end;
        try {
            BlobIngestor.IngestResult result = ingestor.read(listing.name(), (line, bytes, rows) -> {
                if (chunk.add(rows, bytes)) {
                    put(parts, chunk.take());
                }
            });
            end = new Done(result);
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

    private static void put(BlockingQueue<Part> parts, Part part) {
        try {
            parts.put(part);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Stopped();
        }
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
