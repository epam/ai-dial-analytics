package com.epam.aidial.analytics.sync;

import io.airlift.compress.v3.zstd.ZstdJavaInputStream;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Decodes a zstd blob with the pure-Java decoder and sorts its faults the way the failure ledger needs them.
 *
 * <p>Before the decoder sees a frame, a {@link FrameGuard} reads the frame's header and block headers as the blob's
 * bytes stream past. The decoder checks its window limit only against a declared window and only for a compressed
 * block, so the guard, not the decoder, enforces it:
 *
 * <ul>
 *   <li>A frame whose declared window is over {@link #MAX_WINDOW_BYTES}, or a single-segment frame (no window, the
 *       whole content is the window) whose content size is over it, becomes an {@link UnsupportedBlobFormatException}:
 *       the stream is valid zstd, but this decoder does not read it. A single-segment frame is otherwise buffered
 *       whole by the decoder.</li>
 *   <li>A block header whose size is over {@link #MAX_BLOCK_BYTES}, which no valid block exceeds, becomes a
 *       {@link CorruptZstdException}.</li>
 *   <li>A blob whose decoding ends with a partial frame magic left over becomes an {@link EOFException}, transient
 *       like a truncated gzip stream. A blob that ends exactly at a frame boundary cannot be told from a complete one.</li>
 * </ul>
 *
 * <p>The decoder's own faults are sorted as follows:
 *
 * <ul>
 *   <li>A fault of the blob read itself propagates unchanged.</li>
 *   <li>A decoder fault after the source has ended is a cut-off stream and becomes an {@link EOFException}. The
 *       decoder reports it only as a plain {@code IOException}.</li>
 *   <li>Any other runtime fault of the decoder (a malformed block, a bad checksum, an invalid frame header) becomes a
 *       {@link CorruptZstdException}.</li>
 * </ul>
 *
 * <p>The auto-selecting {@code ZstdInputStream} is not used: it may load a bundled native library that links against
 * glibc and fails on a musl runtime.
 */
final class ZstdBlobInputStream extends InputStream {

    /** The largest window the decoder reads, the size the zstd format recommends every decoder support. */
    static final long MAX_WINDOW_BYTES = 8L << 20;
    /** The largest block the zstd format allows. */
    static final int MAX_BLOCK_BYTES = 128 << 10;

    private final SourceTracker source;
    private final ZstdJavaInputStream decoder;

    /**
     * @param raw           the blob, positioned at its first frame's magic
     * @param onReadable    run once, when the first frame's header is accepted
     * @param onUnsupported run once, when the first frame's header is refused for its window
     */
    ZstdBlobInputStream(InputStream raw, Runnable onReadable, Runnable onUnsupported) {
        this.source = new SourceTracker(raw, new FrameGuard(onReadable, onUnsupported));
        this.decoder = new ZstdJavaInputStream(source);
    }

    @Override
    public int read() throws IOException {
        int result;
        try {
            result = decoder.read();
        } catch (IOException | RuntimeException ex) {
            throw translate(ex);
        }
        return checkEnd(result);
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int result;
        try {
            result = decoder.read(buffer, offset, length);
        } catch (IOException | RuntimeException ex) {
            throw translate(ex);
        }
        return checkEnd(result);
    }

    /**
     * The decoder ends quietly between frames when fewer bytes than a frame magic are left, so a blob cut one to three
     * bytes into its next frame would pass as complete.
     */
    private int checkEnd(int result) throws EOFException {
        if (result < 0 && !source.guard.atBoundary()) {
            throw new EOFException("zstd stream ends inside a frame");
        }
        return result;
    }

    @Override
    public void close() throws IOException {
        decoder.close();
    }

    private IOException translate(Exception ex) {
        if (ex instanceof GuardException guard) {
            return guard.verdict;
        }
        if (source.failed) {
            return ex instanceof IOException io ? io : new IOException(ex.getMessage(), ex);
        }
        if (ex instanceof RuntimeException) {
            return new CorruptZstdException("Invalid zstd stream: " + ex.getMessage(), ex);
        }
        if (source.ended && !(ex instanceof EOFException)) {
            EOFException eof = new EOFException("Unexpected end of zstd input: " + ex.getMessage());
            eof.initCause(ex);
            return eof;
        }
        return (IOException) ex;
    }

    /** Carries the guard's verdict through the decoder, so it is not mistaken for a fault of the blob read. */
    private static final class GuardException extends IOException {

        private final IOException verdict;

        GuardException(IOException verdict) {
            super(verdict.getMessage(), verdict);
            this.verdict = verdict;
        }
    }

    /** Records whether the blob read ended or failed, so a decoder fault can be told apart from a read fault. */
    private static final class SourceTracker extends FilterInputStream {

        private final FrameGuard guard;
        private boolean ended;
        private boolean failed;

        SourceTracker(InputStream in, FrameGuard guard) {
            super(in);
            this.guard = guard;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int result = read(one, 0, 1);
            return result < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int result;
            try {
                result = super.read(buffer, offset, length);
            } catch (IOException | RuntimeException ex) {
                failed = true;
                throw ex;
            }
            if (result < 0) {
                ended = true;
                return result;
            }
            try {
                guard.accept(buffer, offset, result);
            } catch (UnsupportedBlobFormatException | CorruptZstdException verdict) {
                throw new GuardException(verdict);
            }
            return result;
        }
    }

    /**
     * Follows the zstd frame layout over the raw bytes: frame magic, frame header, block headers and their bodies, and
     * the optional content checksum. It reads no compressed data. On bytes it does not recognise (another magic, a
     * reserved block type) it stops following and leaves the verdict to the decoder.
     */
    private static final class FrameGuard {

        private static final int MAGIC = 0xFD2FB528;
        private static final int MAX_HEADER = 14;

        private enum State { MAGIC, DESCRIPTOR, HEADER, BLOCK_HEADER, SKIP, OFF }

        private final Runnable onReadable;
        private final Runnable onUnsupported;
        private final byte[] field = new byte[MAX_HEADER];
        private State state = State.MAGIC;
        private int filled;
        private int needed = 4;
        private long skip;
        private boolean afterSkipEndsFrame;
        private int descriptor;
        private boolean firstFrame = true;

        FrameGuard(Runnable onReadable, Runnable onUnsupported) {
            this.onReadable = onReadable;
            this.onUnsupported = onUnsupported;
        }

        void accept(byte[] buffer, int offset, int length) throws IOException {
            int at = offset;
            int end = offset + length;
            while (at < end && state != State.OFF) {
                if (state == State.SKIP) {
                    int step = (int) Math.min(skip, end - at);
                    at += step;
                    skip -= step;
                    if (skip == 0) {
                        afterSkip();
                    }
                    continue;
                }
                int step = Math.min(needed - filled, end - at);
                System.arraycopy(buffer, at, field, filled, step);
                at += step;
                filled += step;
                if (filled == needed) {
                    filled = 0;
                    fieldComplete();
                }
            }
        }

        /** Whether every byte seen so far belongs to a whole frame, or the guard has stopped following. */
        boolean atBoundary() {
            return state == State.OFF || state == State.MAGIC && filled == 0;
        }

        private void fieldComplete() throws IOException {
            switch (state) {
                case MAGIC -> {
                    if (littleEndian(4) != MAGIC) {
                        state = State.OFF;
                        return;
                    }
                    expect(State.DESCRIPTOR, 1);
                }
                case DESCRIPTOR -> {
                    descriptor = field[0] & 0xFF;
                    int dictionaryBytes = (descriptor & 0b11) == 0 ? 0 : 1 << ((descriptor & 0b11) - 1);
                    int contentSizeFlag = descriptor >>> 6;
                    int contentSizeBytes = contentSizeFlag == 0 ? (singleSegment() ? 1 : 0) : 1 << contentSizeFlag;
                    // Never empty: a frame has either a window descriptor or, single-segment, a content size.
                    expect(State.HEADER, (singleSegment() ? 0 : 1) + dictionaryBytes + contentSizeBytes);
                }
                case HEADER -> headerComplete();
                case BLOCK_HEADER -> {
                    int header = littleEndian(3);
                    int type = header >>> 1 & 0b11;
                    int size = header >>> 3;
                    if (type == 3) {
                        state = State.OFF;
                        return;
                    }
                    if (size > MAX_BLOCK_BYTES) {
                        throw new CorruptZstdException("Invalid zstd stream: block size " + size + " is over the "
                                + MAX_BLOCK_BYTES + " bytes the format allows", null);
                    }
                    boolean lastBlock = (header & 1) != 0;
                    boolean hasChecksum = (descriptor & 0b100) != 0;
                    skip = (type == 1 ? 1 : size) + (lastBlock && hasChecksum ? 4 : 0);
                    afterSkipEndsFrame = lastBlock;
                    state = State.SKIP;
                    if (skip == 0) {
                        afterSkip();
                    }
                }
                default -> throw new IllegalStateException("No field is read in state " + state);
            }
        }

        private void headerComplete() throws UnsupportedBlobFormatException {
            String refusal = null;
            if (!singleSegment()) {
                int exponent = (field[0] & 0xFF) >>> 3;
                int mantissa = field[0] & 0b111;
                long base = 1L << (10 + exponent);
                long window = base + base / 8 * mantissa;
                if (window > MAX_WINDOW_BYTES) {
                    refusal = "zstd frame declares a " + window + "-byte window";
                }
            } else {
                long contentSize = contentSize();
                if (Long.compareUnsigned(contentSize, MAX_WINDOW_BYTES) > 0) {
                    refusal = "single-segment zstd frame holds " + Long.toUnsignedString(contentSize)
                            + " bytes, all of which are its window";
                }
            }
            boolean first = firstFrame;
            firstFrame = false;
            if (refusal != null) {
                state = State.OFF;
                if (first) {
                    onUnsupported.run();
                }
                throw new UnsupportedBlobFormatException(refusal + ", over the " + (MAX_WINDOW_BYTES >> 20)
                        + " MiB the decoder supports");
            }
            if (first) {
                onReadable.run();
            }
            expect(State.BLOCK_HEADER, 3);
        }

        /** The frame's content size, from the last field of the header; only called for a single-segment frame. */
        private long contentSize() {
            int contentSizeFlag = descriptor >>> 6;
            int bytes = contentSizeFlag == 0 ? 1 : 1 << contentSizeFlag;
            int at = needed - bytes;
            long value = 0;
            for (int i = bytes - 1; i >= 0; i--) {
                value = value << 8 | field[at + i] & 0xFF;
            }
            return contentSizeFlag == 1 ? value + 256 : value;
        }

        private void afterSkip() {
            if (afterSkipEndsFrame) {
                expect(State.MAGIC, 4);
            } else {
                expect(State.BLOCK_HEADER, 3);
            }
        }

        private void expect(State next, int bytes) {
            state = next;
            needed = bytes;
            filled = 0;
        }

        private boolean singleSegment() {
            return (descriptor & 0b10_0000) != 0;
        }

        private int littleEndian(int bytes) {
            int value = 0;
            for (int i = bytes - 1; i >= 0; i--) {
                value = value << 8 | field[i] & 0xFF;
            }
            return value;
        }
    }
}
