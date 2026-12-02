package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.Client;
import com.clickhouse.client.api.ClientConfigProperties;
import com.clickhouse.client.api.data_formats.ClickHouseBinaryFormatReader;
import com.clickhouse.client.api.data_formats.RowBinaryWithNamesAndTypesFormatReader;
import com.clickhouse.client.api.data_formats.internal.BinaryStreamReader;
import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.client.api.query.QueryResponse;
import com.clickhouse.client.api.query.QuerySettings;
import com.clickhouse.data.ClickHouseColumn;
import com.clickhouse.data.ClickHouseFormat;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaMeters;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaScope;
import com.epam.aidial.analytics.clickhouse.replication.ReplicaTarget;
import com.epam.aidial.analytics.configuration.ClickHouseProperties;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The only component that knows about ClickHouse. Opens a read-only HTTP connection from
 * configuration and runs read queries against it on demand (no caching). Failures ClickHouse could not
 * serve — transport, and server-side resource exhaustion — are translated into
 * {@link ClickHouseUnavailableException}; statements it rejected surface as
 * {@link ClickHouseQueryException}. {@link ClickHouseFailures} draws the line. Raw ClickHouse messages and
 * stack traces are never propagated to callers.
 *
 * <p>The underlying {@link Client} is created lazily on first use so the service still boots (and
 * stays healthy) when ClickHouse is unreachable; the failure then surfaces per-request as a 503.
 *
 * <p><b>Which replica.</b> A statement executes on the replica bound by {@link ReplicaScope} — a pipeline run's home
 * or a user query's replica — and on the primary ({@code clickhouse.host}) when none is bound. A statement that
 * cannot connect to a bound non-primary replica reports it unreachable, so this instance stops routing to it until
 * the next discovery refresh.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ClickHouseClientWrapper {

    /** What a query id ADAS mints looks like; only such an id is ever spliced into a {@code KILL QUERY}. */
    private static final Pattern SAFE_QUERY_ID = Pattern.compile("[A-Za-z0-9-]+");

    /** Whether a refused kill was already reported at WARN; after the first, refusals go to debug. */
    private static final AtomicBoolean KILL_REFUSAL_REPORTED = new AtomicBoolean();

    private final ClickHouseProperties properties;
    private final ClickHouseSpans clickHouseSpans;
    private final ReplicaMeters replicaMeters;
    private volatile Client client;

    /**
     * Runs an arbitrary read query and returns the raw records. Transport failures and server-side
     * resource exhaustion surface as {@link ClickHouseUnavailableException} (503); any other failure is
     * treated as a query error ({@link ClickHouseQueryException}, mapped to 400), since the rendered SQL is
     * the only client-controlled input on this path. Raw ClickHouse messages are never propagated to
     * callers.
     *
     * <p><b>Not for pipeline statements.</b> It takes no settings, so a statement run through it carries no
     * {@code pipeline.budget.*} ceiling and no query id; every pipeline read goes through
     * {@link #query(String, QuerySettings)}.
     *
     * @param sql a complete, self-contained SQL statement (parameters already inlined)
     */
    public List<GenericRecord> query(String sql) {
        return execute(null, client -> client.queryAll(sql));
    }

    /**
     * Runs a read query with per-call ClickHouse query settings (e.g. {@code final = 1} to force
     * latest-version-wins deduplication of {@code ReplacingMergeTree} reads). Error translation is
     * identical to {@link #query(String)}. The plain {@link #query(String)} keeps today's behavior for
     * callers that must not carry these settings (schema validation, data-sync reads).
     *
     * @param sql      a complete, self-contained SQL statement (parameters already inlined)
     * @param settings the per-query ClickHouse settings to run the statement under
     */
    public List<GenericRecord> query(String sql, QuerySettings settings) {
        return execute(settings.getQueryId(), client -> client.queryAll(sql, settings));
    }

    /**
     * As {@link #query(String, QuerySettings)}, binding {@code params} server-side ({@code {name:Type}} placeholders in
     * {@code sql}). For statements ADAS writes itself whose values come from data it read, never from a caller.
     */
    public List<GenericRecord> query(String sql, Map<String, Object> params, QuerySettings settings) {
        return execute(settings.getQueryId(), client -> client.queryAll(sql, params, settings));
    }

    /**
     * Runs a read query and hands each row to {@code row} as it is read off the response, instead of collecting the
     * result first, so neither this process nor ClickHouse holds the whole result: the statement goes out with
     * {@code wait_end_of_query} at its default of {@code 0}, which {@code queryAll}/{@code queryRecords} force to
     * {@code 1}. A row is a fresh map of output column → value, a NULL cell included as {@code null}.
     *
     * <p>{@code killer} receives, before the request is sent, an action that stops the statement from any thread: a
     * {@code KILL QUERY} by its id on the client it runs on, then dropping the response's connection if one is open. A
     * dropped connection alone does not stop a statement that is still computing, and before its first block there is
     * no response to drop. Killing needs {@code SELECT ON system.processes} for the read user; a refusal is logged.
     * {@code killer} may refuse the action by throwing — a caller already cancelled — and the statement is then never
     * sent.
     *
     * <p>A read that ends early — {@code row} threw, or the read failed — drops the connection rather than closing the
     * response, whose graceful close would read the rest of the body first and so let ClickHouse finish the statement
     * for nobody (see {@link StreamedResponses}). Only a read that reached the end of the result closes it.
     *
     * <p>Failures are translated as {@link #query(String, QuerySettings)} translates them, those raised partway through
     * the response included: ClickHouse writes such an error into the body, which {@link ExceptionBlockGuard} takes out
     * before the reader could decode it as rows, raising it with its ClickHouse code. A failure thrown by {@code row} or
     * {@code killer} propagates untouched. The span covers the whole read.
     *
     * @param settings must carry the statement's query id, which the kill names
     */
    public void stream(String sql, QuerySettings settings, Consumer<Runnable> killer, Consumer<Map<String, Object>> row) {
        final String queryId = settings.getQueryId();
        if (queryId == null || !SAFE_QUERY_ID.matcher(queryId).matches()) {
            throw new IllegalArgumentException("a streamed statement needs an ADAS-minted query id, got " + queryId);
        }
        execute(queryId, client -> {
            final AtomicReference<QueryResponse> open = new AtomicReference<>();
            final AtomicBoolean killed = new AtomicBoolean();
            try {
                killer.accept(() -> {
                    killed.set(true);
                    kill(client, queryId, open);
                });
            } catch (RuntimeException ex) {
                throw new RowFailure(ex);
            }
            final QueryResponse response;
            try {
                response = client.query(sql, uncompressed(settings)).get();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while opening a ClickHouse stream", ex);
            } catch (ExecutionException ex) {
                throw new IllegalStateException("ClickHouse stream failed to open", ex.getCause());
            }
            open.set(response);
            boolean complete = false;
            try {
                if (killed.get()) {
                    // Killed while the request was in flight: the kill found nothing to drop, so drop it here.
                    throw new IllegalStateException("the streamed statement was killed before its response opened");
                }
                final ClickHouseBinaryFormatReader reader = reader(response, queryId);
                final List<String> columns = reader.getSchema().getColumns().stream().map(ClickHouseColumn::getColumnName).toList();
                while (reader.hasNext()) {
                    reader.next();
                    final Map<String, Object> values = new LinkedHashMap<>(columns.size());
                    for (int i = 0; i < columns.size(); i++) {
                        values.put(columns.get(i), reader.readValue(i + 1));
                    }
                    try {
                        row.accept(values);
                    } catch (RuntimeException ex) {
                        throw new RowFailure(ex);
                    }
                }
                complete = true;
            } catch (RowFailure ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new IllegalStateException("ClickHouse stream failed", ex);
            } finally {
                if (complete) {
                    closeQuietly(response);
                } else {
                    StreamedResponses.abort(response);
                }
            }
            return null;
        });
    }

    /**
     * {@code settings} with ClickHouse's own response compression off, for a streamed statement only. A mid-response
     * error is written inside the last compressed frame, and client-v2's LZ4 stream, asked for more bytes than that frame
     * holds, goes on to the next frame, meets the broken body and throws — losing the decoded error text, and with it the
     * error's code, and on another read boundary handing its bytes on as rows instead. A plain chunked body is read
     * chunk by chunk, so {@link ExceptionBlockGuard} always sees the whole block. The caller's object is not changed,
     * because the rebuild statements copy it.
     */
    private static QuerySettings uncompressed(QuerySettings settings) {
        final QuerySettings request = new QuerySettings();
        settings.getAllSettings().forEach(request::setOption);
        return request.setOption(ClientConfigProperties.COMPRESS_SERVER_RESPONSE.getKey(), Boolean.FALSE);
    }

    /**
     * The row reader {@code client.newBinaryFormatReader} would build — the same format and allocator, and no type
     * hints, which this service never configures — over the body with ClickHouse's mid-response error block taken out
     * (see {@link ExceptionBlockGuard}).
     */
    private static ClickHouseBinaryFormatReader reader(QueryResponse response, String queryId) {
        if (response.getFormat() != ClickHouseFormat.RowBinaryWithNamesAndTypes) {
            throw new IllegalStateException("a streamed statement answered in " + response.getFormat());
        }
        final String tag = StreamedResponses.exceptionTag(response);
        final InputStream body = tag == null ? response.getInputStream()
                : new ExceptionBlockGuard(response.getInputStream(), tag, queryId);
        return new RowBinaryWithNamesAndTypesFormatReader(body, response.getSettings(),
                new BinaryStreamReader.DefaultByteBufferAllocator());
    }

    private static void closeQuietly(QueryResponse response) {
        try {
            response.close();
        } catch (Exception ex) {
            log.debug("Error closing a ClickHouse stream", ex);
        }
    }

    private static void kill(Client client, String queryId, AtomicReference<QueryResponse> open) {
        try {
            client.queryAll("KILL QUERY WHERE query_id = '" + queryId + "' ASYNC");
        } catch (RuntimeException ex) {
            if (ClickHouseFailures.isAccessDenied(ex) && KILL_REFUSAL_REPORTED.compareAndSet(false, true)) {
                log.warn("Could not kill streamed statement {}: the read user needs SELECT ON system.processes", queryId);
            } else {
                log.debug("Could not kill streamed statement {}", queryId, ex);
            }
        }
        // Dropped, never closed: a graceful close here would race the reading thread on the same body stream.
        StreamedResponses.abort(open.get());
    }

    /** Carries a failure the caller's row callback threw past the ClickHouse error translation, which it must not get. */
    private static final class RowFailure extends RuntimeException {
        RowFailure(RuntimeException cause) {
            super(cause);
        }
    }

    private <T> T execute(String queryId, Function<Client, T> call) {
        final Optional<ReplicaTarget> target = ReplicaScope.current();
        return clickHouseSpans.query(queryId, () -> {
            try {
                final Client bound = target.map(ReplicaTarget::readClient).orElseGet(this::primaryClient);
                target.ifPresentOrElse(t -> replicaMeters.statement(t.route(), t.name()), replicaMeters::unboundStatement);
                return call.apply(bound);
            } catch (RowFailure ex) {
                throw (RuntimeException) ex.getCause();
            } catch (Exception ex) {
                if (target.isPresent() && !target.get().primary() && ClickHouseFailures.isConnectFailure(ex)) {
                    target.get().unreachable();
                }
                if (ClickHouseFailures.isUnavailable(ex)) {
                    throw new ClickHouseUnavailableException("ClickHouse is unreachable", ex);
                }
                throw new ClickHouseQueryException("ClickHouse rejected the query", ex);
            }
        });
    }

    /** The primary's read client, built on first use; what an unbound statement uses. */
    public Client primaryClient() {
        Client local = client;
        if (local == null) {
            synchronized (this) {
                local = client;
                if (local == null) {
                    local = buildClient();
                    client = local;
                }
            }
        }
        return local;
    }

    private Client buildClient() {
        return ClickHouseClients.builder(properties, properties.user(), properties.password()).build();
    }

    @PreDestroy
    void shutdown() {
        Client local = client;
        if (local != null) {
            try {
                local.close();
            } catch (Exception ex) {
                log.debug("Error closing ClickHouse client", ex);
            }
        }
    }
}
