package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.ServerException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A response body with ClickHouse's mid-response error block taken out of the data and raised instead.
 *
 * <p>When ClickHouse fails a statement after it has started the body, it writes the error into the body itself —
 * {@code \r\n__exception__\r\n<tag>\r\n<message>\n<size> <tag>\r\n__exception__\r\n}, the tag being the one the
 * {@code X-ClickHouse-Exception-Tag} header announced — and closes the connection without the closing chunk. client-v2
 * 0.9.8 knows nothing of the block: the row reader decodes its bytes as more rows (measured on 26.8: a string row
 * {@code "\n__exception_"}, nonsense numbers) and only then meets the broken body. This stream holds back as many
 * bytes as the block's opening, so no byte of it reaches the reader, and raises the block's error — its ClickHouse code
 * intact, so a timeout or a memory ceiling is still recognised as one — the moment the reader would reach it.
 *
 * <p>The opening carries the per-response random tag, so data that merely looks like the marker never matches. A body
 * that breaks without a block (the connection dropped) raises the underlying failure, giving up the bytes still held
 * back: the result is incomplete either way, and only a body that ended cleanly releases them.
 */
final class ExceptionBlockGuard extends InputStream {

    /** How much of the block's text is read to report it; ClickHouse's messages are far shorter. */
    private static final int MAX_MESSAGE_BYTES = 64 * 1024;

    private static final Pattern CODE = Pattern.compile("Code: (\\d+)\\.");

    private final InputStream in;
    private final byte[] opening;
    private final String tag;
    private final String queryId;
    private byte[] buffer = new byte[64 * 1024];
    private int pos;
    private int limit;
    /** Window positions before this were checked and start no opening that fits in the window. */
    private int checkedTo;
    private boolean eof;
    private IOException failure;

    ExceptionBlockGuard(InputStream in, String tag, String queryId) {
        this.in = in;
        this.opening = ("\r\n__exception__\r\n" + tag + "\r\n").getBytes(StandardCharsets.US_ASCII);
        this.tag = tag;
        this.queryId = queryId;
    }

    @Override
    public int read() throws IOException {
        // The row reader takes every null flag and length byte through here; a byte before checkedTo starts no opening.
        if (pos < checkedTo) {
            return buffer[pos++] & 0xff;
        }
        final byte[] one = new byte[1];
        final int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        while (true) {
            if (failure != null) {
                throw failure;
            }
            final int block = find();
            if (block >= 0) {
                if (block > pos) {
                    return release(b, off, len, block);
                }
                failure = blockFailure(block);
                throw failure;
            }
            // A byte this far from the window's end cannot start an opening the window does not already show.
            final int safe = eof ? limit : limit - (opening.length - 1);
            if (safe > pos) {
                return release(b, off, len, safe);
            }
            if (eof) {
                return -1;
            }
            fill();
        }
    }

    @Override
    public void close() throws IOException {
        in.close();
    }

    private int release(byte[] b, int off, int len, int upTo) {
        final int n = Math.min(len, upTo - pos);
        System.arraycopy(buffer, pos, b, off, n);
        pos += n;
        return n;
    }

    /** The window position where the block opens, or {@code -1}; each start position is checked once. */
    private int find() {
        final int last = limit - opening.length;
        for (int i = Math.max(pos, checkedTo); i <= last; i++) {
            if (buffer[i] == opening[0] && Arrays.equals(buffer, i, i + opening.length, opening, 0, opening.length)) {
                return i;
            }
        }
        checkedTo = Math.max(checkedTo, last + 1);
        return -1;
    }

    private void fill() throws IOException {
        if (pos > 0) {
            System.arraycopy(buffer, pos, buffer, 0, limit - pos);
            limit -= pos;
            checkedTo = Math.max(0, checkedTo - pos);
            pos = 0;
        }
        if (limit == buffer.length) {
            buffer = Arrays.copyOf(buffer, buffer.length * 2);
        }
        try {
            final int n = in.read(buffer, limit, buffer.length - limit);
            if (n < 0) {
                eof = true;
            } else {
                limit += n;
            }
        } catch (IOException ex) {
            failure = ex;
            throw ex;
        }
    }

    /** The block's own error, read from the rest of the body, which ends with the broken connection. */
    private IOException blockFailure(int block) {
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        text.write(buffer, block + opening.length, limit - block - opening.length);
        final byte[] chunk = new byte[8192];
        try {
            int n;
            while (text.size() < MAX_MESSAGE_BYTES && (n = in.read(chunk)) >= 0) {
                text.write(chunk, 0, n);
            }
        } catch (IOException expected) {
            // The connection closes without the closing chunk right after the block.
        }
        final String body = text.toString(StandardCharsets.UTF_8);
        // The message may hold line breaks of its own, so it ends at the trailer's line, not at the first break.
        final int trailer = body.lastIndexOf(" " + tag + "\r\n");
        final int end = trailer < 0 ? body.indexOf('\n') : body.lastIndexOf('\n', trailer);
        final String message = (end >= 0 ? body.substring(0, end) : body).strip();
        final Matcher code = CODE.matcher(message);
        final ServerException server = new ServerException(code.find() ? Integer.parseInt(code.group(1)) : 0, message, 500, queryId);
        return new IOException("ClickHouse failed the statement partway through its response", server);
    }
}
