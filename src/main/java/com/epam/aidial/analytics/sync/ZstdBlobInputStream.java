package com.epam.aidial.analytics.sync;

import io.airlift.compress.v3.zstd.ZstdJavaInputStream;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Decodes a zstd blob with the pure-Java decoder and sorts its faults the way the failure ledger needs them.
 *
 * <ul>
 *   <li>A fault of the blob read itself propagates unchanged.</li>
 *   <li>A decoder fault after the source has ended is a cut-off stream and becomes an {@link EOFException}, transient
 *       like a truncated gzip stream. The decoder reports it only as a plain {@code IOException}.</li>
 *   <li>A frame whose window is over the decoder's 8 MiB limit becomes an {@link UnsupportedBlobFormatException}: the
 *       stream is valid zstd, but this decoder cannot read it. The decoder reports it only by its message, which a
 *       test with a reference-encoded fixture pins.</li>
 *   <li>Any other runtime fault of the decoder (a malformed block, a bad checksum, an invalid frame header) becomes a
 *       {@link CorruptZstdException}.</li>
 * </ul>
 *
 * <p>The auto-selecting {@code ZstdInputStream} is not used: it may load a bundled native library that links against
 * glibc and fails on a musl runtime.
 */
final class ZstdBlobInputStream extends InputStream {

    /** The largest window the decoder reads, the size the zstd format recommends every decoder support. */
    static final int MAX_WINDOW_MIB = 8;
    /** How the decoder's message starts when a frame's window is over {@link #MAX_WINDOW_MIB}. */
    private static final String WINDOW_TOO_LARGE = "Window size too large";

    private final SourceTracker source;
    private final ZstdJavaInputStream decoder;

    ZstdBlobInputStream(InputStream raw) {
        this.source = new SourceTracker(raw);
        this.decoder = new ZstdJavaInputStream(source);
    }

    @Override
    public int read() throws IOException {
        try {
            return decoder.read();
        } catch (IOException | RuntimeException ex) {
            throw translate(ex);
        }
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        try {
            return decoder.read(buffer, offset, length);
        } catch (IOException | RuntimeException ex) {
            throw translate(ex);
        }
    }

    @Override
    public void close() throws IOException {
        decoder.close();
    }

    private IOException translate(Exception ex) {
        if (source.failed) {
            return ex instanceof IOException io ? io : new IOException(ex.getMessage(), ex);
        }
        if (ex instanceof RuntimeException && ex.getMessage() != null && ex.getMessage().startsWith(WINDOW_TOO_LARGE)) {
            return new UnsupportedBlobFormatException("zstd frame declares a window over " + MAX_WINDOW_MIB
                    + " MiB, which the decoder does not support: " + ex.getMessage(), ex);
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

    /** Records whether the blob read ended or failed, so a decoder fault can be told apart from a read fault. */
    private static final class SourceTracker extends FilterInputStream {

        private boolean ended;
        private boolean failed;

        SourceTracker(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            return track(() -> super.read());
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return track(() -> super.read(buffer, offset, length));
        }

        private int track(Read read) throws IOException {
            int result;
            try {
                result = read.run();
            } catch (IOException | RuntimeException ex) {
                failed = true;
                throw ex;
            }
            if (result < 0) {
                ended = true;
            }
            return result;
        }

        @FunctionalInterface
        private interface Read {
            int run() throws IOException;
        }
    }
}
