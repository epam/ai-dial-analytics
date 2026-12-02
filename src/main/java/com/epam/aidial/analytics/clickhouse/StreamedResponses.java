package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.query.QueryResponse;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.io.ModalCloseable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * The two things a streamed read needs from a client-v2 response that client-v2 0.9.8 does not expose.
 *
 * <ul>
 *   <li><b>Dropping the connection</b> ({@link #abort}). {@link QueryResponse#close()} closes the HTTP response
 *       gracefully, and httpclient5's graceful close reads and discards whatever the body still holds before it lets
 *       the connection go: a stream given up early — cancelled, out of time, or failed in this process — would keep
 *       reading the result to its end, and ClickHouse would keep computing it. {@link CloseMode#IMMEDIATE} skips that
 *       and shuts the connection, which ClickHouse notices at its next write. It is also what unblocks a read in
 *       progress on another thread, which a graceful close would race on the same body stream.</li>
 *   <li><b>The exception tag</b> ({@link #exceptionTag}). ClickHouse names, in the {@code X-ClickHouse-Exception-Tag}
 *       header, the tag it brackets an error with when it fails a statement after the body started; client-v2 copies
 *       only a fixed list of headers into {@link QueryResponse#getResponseHeaders()}, and this one is not on it.</li>
 * </ul>
 *
 * <p>shortcut: both read client-v2 0.9.8's private field {@code QueryResponse.httpResponse} reflectively; drop this
 * when client-v2 exposes an abort and the header. {@code ClickHouseStreamIntegrationTest} fails if the field moves: the
 * abort then falls back to the draining close, and a mid-response failure is no longer told apart from rows.
 */
@Slf4j
final class StreamedResponses {

    /** The header naming the tag ClickHouse brackets a mid-response error with. */
    static final String EXCEPTION_TAG_HEADER = "X-ClickHouse-Exception-Tag";

    private static final VarHandle HTTP_RESPONSE = httpResponseHandle();

    private StreamedResponses() {
    }

    /** Shuts {@code response}'s connection at once; safe to call more than once and from any thread. */
    static void abort(QueryResponse response) {
        if (response == null) {
            return;
        }
        if (httpResponse(response) instanceof ModalCloseable closeable) {
            closeable.close(CloseMode.IMMEDIATE);
            return;
        }
        try {
            response.close();
        } catch (Exception ex) {
            log.debug("Error closing a ClickHouse stream", ex);
        }
    }

    /** The tag ClickHouse would bracket a mid-response error with, or {@code null} when it sent none. */
    static String exceptionTag(QueryResponse response) {
        final ClassicHttpResponse http = httpResponse(response);
        final Header header = http == null ? null : http.getFirstHeader(EXCEPTION_TAG_HEADER);
        return header == null || header.getValue().isBlank() ? null : header.getValue();
    }

    private static ClassicHttpResponse httpResponse(QueryResponse response) {
        return HTTP_RESPONSE == null ? null : (ClassicHttpResponse) HTTP_RESPONSE.get(response);
    }

    private static VarHandle httpResponseHandle() {
        try {
            return MethodHandles.privateLookupIn(QueryResponse.class, MethodHandles.lookup())
                    .findVarHandle(QueryResponse.class, "httpResponse", ClassicHttpResponse.class);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            log.warn("client-v2 QueryResponse has no httpResponse field: an abandoned stream will drain its response,"
                    + " and a mid-response failure will not be told apart from rows", ex);
            return null;
        }
    }
}
