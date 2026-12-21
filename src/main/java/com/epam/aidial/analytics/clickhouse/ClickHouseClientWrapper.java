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
import com.epam.aidial.analytics.configuration.FlightProperties;
import com.epam.aidial.analytics.configuration.QueryCsvProperties;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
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
public class ClickHouseClientWrapper {

    /** What a query id ADAS mints looks like; only such an id is ever spliced into a {@code KILL QUERY}. */
    private static final Pattern SAFE_QUERY_ID = Pattern.compile("[A-Za-z0-9-]+");

    /** Whether a refused kill was already reported at WARN; after the first, refusals go to debug. */
    private static final AtomicBoolean KILL_REFUSAL_REPORTED = new AtomicBoolean();

    /** Whether a streamed response without the exception-tag header was already reported. */
    private static final AtomicBoolean TAG_MISSING_REPORTED = new AtomicBoolean();

    /** What a statement with no id of its own is named when its caller may cancel it: {@code adas-query-read-{uuid}}. */
    private static final StatementTag CANCELLABLE_READ = new StatementTag("query", "read");

    /** Why a streamed response without the exception-tag header is refused, for the log and the caller alike. */
    private static final String NO_EXCEPTION_TAG = "ClickHouse sent no " + StreamedResponses.EXCEPTION_TAG_HEADER
            + " header, so a failure partway through a streamed result could not be told from rows. Streaming needs"
            + " ClickHouse 26.3 LTS or newer, reached without a proxy that drops the header; a positive flight.max-rows,"
            + " or query.csv.streaming=false, reads without streaming.";

    private static final int KILL_ATTEMPTS = 5;
    private static final long KILL_RETRY_PAUSE_MILLIS = 200;

    private final ClickHouseProperties properties;
    private final ClickHouseSpans clickHouseSpans;
    private final ReplicaMeters replicaMeters;
    private final int readConnections;
    private volatile Client client;

    @Autowired
    public ClickHouseClientWrapper(ClickHouseProperties properties, ClickHouseSpans clickHouseSpans, ReplicaMeters replicaMeters,
            FlightProperties flight, QueryCsvProperties csv) {
        this(properties, clickHouseSpans, replicaMeters,
                ClickHouseClients.readConnections(flight.enabled(), flight.maxConcurrentStreams(), csv.streaming(), csv.maxConcurrentStreams()));
    }

    ClickHouseClientWrapper(ClickHouseProperties properties, ClickHouseSpans clickHouseSpans, ReplicaMeters replicaMeters,
            int readConnections) {
        this.properties = properties;
        this.clickHouseSpans = clickHouseSpans;
        this.replicaMeters = replicaMeters;
        this.readConnections = readConnections;
    }

    /** The connection pool size of every read client, the primary's and each replica's (see {@link ClickHouseClients#readConnections}). */
    public int readConnections() {
        return readConnections;
    }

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
        final QuerySettings request = identified(settings);
        return execute(request.getQueryId(), client -> stoppable(client, request.getQueryId(), () -> { },
                () -> client.queryAll(sql, request)));
    }

    /**
     * As {@link #query(String, QuerySettings)}, binding {@code params} server-side ({@code {name:Type}} placeholders in
     * {@code sql}). For statements ADAS writes itself whose values come from data it read, never from a caller.
     */
    public List<GenericRecord> query(String sql, Map<String, Object> params, QuerySettings settings) {
        final QuerySettings request = identified(settings);
        return execute(request.getQueryId(), client -> stoppable(client, request.getQueryId(), () -> { },
                () -> client.queryAll(sql, params, request)));
    }

    /**
     * Runs a read query and hands each row to {@code row} as it is read off the response, instead of collecting the
     * result first, so neither this process nor ClickHouse holds the whole result: the statement goes out with
     * {@code wait_end_of_query} at its default of {@code 0}, which {@code queryAll}/{@code queryRecords} force to
     * {@code 1}. A row is a fresh map of output column → value, a NULL cell included as {@code null}, and a {@code JSON}
     * cell, or each one in an array of them, as the nested document it stores rather than the client's flat path map (see
     * {@link JsonDocuments}).
     *
     * <p>A bound {@link QueryCancellation} stops the statement from any thread (see {@link #stoppable}), and a
     * statement whose caller already cancelled is never sent.
     *
     * <p>A read that ends early — {@code row} threw, or the read failed — drops the connection rather than closing the
     * response, whose graceful close would read the rest of the body first and so let ClickHouse finish the statement
     * for nobody (see {@link StreamedResponses}). Only a read that reached the end of the result closes it.
     *
     * <p>Failures are translated as {@link #query(String, QuerySettings)} translates them, those raised partway through
     * the response included: ClickHouse writes such an error into the body, which {@link ExceptionBlockGuard} takes out
     * before the reader could decode it as rows, raising it with its ClickHouse code. A failure thrown by {@code row}
     * propagates untouched. The span covers the whole read.
     *
     * @param settings must carry the statement's query id, which a kill names
     */
    public void stream(String sql, QuerySettings settings, Consumer<Map<String, Object>> row) {
        final String queryId = settings.getQueryId();
        if (queryId == null || !SAFE_QUERY_ID.matcher(queryId).matches()) {
            throw new IllegalArgumentException("a streamed statement needs an ADAS-minted query id, got " + queryId);
        }
        execute(queryId, client -> {
            final AtomicReference<QueryResponse> open = new AtomicReference<>();
            return stoppable(client, queryId, () -> StreamedResponses.abort(open.get()), () -> {
                read(client, sql, settings, open, row);
                return null;
            });
        });
    }

    private static void read(Client client, String sql, QuerySettings settings, AtomicReference<QueryResponse> open,
            Consumer<Map<String, Object>> row) {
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
            if (QueryCancellation.current().filter(QueryCancellation::cancelled).isPresent()) {
                // Cancelled while the request was in flight: the cancel found no response to drop, so drop it here.
                throw new QueryCancellation.Cancelled();
            }
            final ClickHouseBinaryFormatReader reader = reader(response, settings.getQueryId());
            final List<ClickHouseColumn> schema = reader.getSchema().getColumns();
            final List<String> columns = schema.stream().map(ClickHouseColumn::getColumnName).toList();
            final boolean[] documents = new boolean[columns.size()];
            for (int i = 0; i < documents.length; i++) {
                documents[i] = JsonDocuments.isDocument(schema.get(i));
            }
            while (reader.hasNext()) {
                reader.next();
                final Map<String, Object> values = new LinkedHashMap<>(columns.size());
                for (int i = 0; i < columns.size(); i++) {
                    final Object value = reader.readValue(i + 1);
                    values.put(columns.get(i), documents[i] ? JsonDocuments.document(value) : value);
                }
                try {
                    row.accept(values);
                } catch (RuntimeException ex) {
                    throw new RowFailure(ex);
                }
            }
            complete = true;
        } catch (RowFailure | QueryCancellation.Cancelled ex) {
            throw ex;
        } catch (ClickHouseUnavailableException ex) {
            // The refusal of a response without the exception tag: it keeps its own message.
            throw new RowFailure(ex);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("ClickHouse stream failed", ex);
        } finally {
            if (complete) {
                closeQuietly(response);
            } else {
                StreamedResponses.abort(response);
            }
        }
    }

    /**
     * {@code settings} with a query id of their own when a {@link QueryCancellation} is bound and they carry none, so the
     * statement can be killed by it. The caller's object is not changed.
     */
    private static QuerySettings identified(QuerySettings settings) {
        if (settings.getQueryId() != null || QueryCancellation.current().isEmpty()) {
            return settings;
        }
        return copy(settings).setQueryId(CANCELLABLE_READ.mint());
    }

    /**
     * Runs {@code statement} so that a bound {@link QueryCancellation} can stop it from any thread: {@code drop} first,
     * which is local and frees a reader blocked on a replica that stopped answering, then a {@code KILL QUERY} by the
     * statement's id on the client it runs on. A dropped connection alone does not stop a statement that is still
     * computing, and before its first block there is no response to drop. Killing needs {@code SELECT ON
     * system.processes} for the read user; a refusal is logged. A statement whose caller already cancelled is not
     * started. With nothing bound, or no id ADAS minted, the statement runs as it is.
     */
    private static <T> T stoppable(Client client, String queryId, Runnable drop, Supplier<T> statement) {
        final QueryCancellation cancellation = QueryCancellation.current().orElse(null);
        if (cancellation == null || queryId == null || !SAFE_QUERY_ID.matcher(queryId).matches()) {
            return statement.get();
        }
        final AtomicBoolean running = new AtomicBoolean(true);
        final Runnable kill = () -> {
            drop.run();
            kill(client, queryId, running::get);
        };
        try {
            cancellation.started(kill);
            return statement.get();
        } finally {
            running.set(false);
            cancellation.finished(kill);
        }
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
        return copy(settings).setOption(ClientConfigProperties.COMPRESS_SERVER_RESPONSE.getKey(), Boolean.FALSE);
    }

    private static QuerySettings copy(QuerySettings settings) {
        final QuerySettings copy = new QuerySettings();
        settings.getAllSettings().forEach(copy::setOption);
        return copy;
    }

    /**
     * The row reader {@code client.newBinaryFormatReader} would build — the same format and allocator, and no type
     * hints, which this service never configures — over the body with ClickHouse's mid-response error block taken out
     * (see {@link ExceptionBlockGuard}). ClickHouse names the block's tag in a response header. A response without
     * it (an older server, a proxy that drops the header, a driver whose response this build cannot read) is refused:
     * the block could not be found, and its text would be decoded as rows.
     */
    private static ClickHouseBinaryFormatReader reader(QueryResponse response, String queryId) {
        if (response.getFormat() != ClickHouseFormat.RowBinaryWithNamesAndTypes) {
            throw new IllegalStateException("a streamed statement answered in " + response.getFormat());
        }
        final String tag = StreamedResponses.exceptionTag(response);
        if (tag == null) {
            if (TAG_MISSING_REPORTED.compareAndSet(false, true)) {
                log.warn(NO_EXCEPTION_TAG);
            }
            throw new ClickHouseUnavailableException(NO_EXCEPTION_TAG, null);
        }
        final InputStream body = new ExceptionBlockGuard(response.getInputStream(), tag, queryId);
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

    /**
     * Kills {@code queryId} on {@code client}. A kill can reach ClickHouse before the statement it names is registered
     * there, and then matches nothing, so it is repeated a few times while the statement is still {@code running}. The
     * first kill is sent whatever {@code running} says: dropping a response ends the read here at once, while ClickHouse
     * may compute on until its next write.
     *
     * <p>shortcut: the retries stop after about a second, so a statement that waits longer than that for a pooled
     * connection is sent after them and runs to its ceiling; upgrade to a recheck at send time if that shows up.
     */
    private static void kill(Client client, String queryId, BooleanSupplier running) {
        try {
            for (int attempt = 0; attempt < KILL_ATTEMPTS && (attempt == 0 || running.getAsBoolean()); attempt++) {
                if (!client.queryAll("KILL QUERY WHERE query_id = '" + queryId + "' ASYNC").isEmpty()) {
                    return;
                }
                Thread.sleep(KILL_RETRY_PAUSE_MILLIS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            if (ClickHouseFailures.isAccessDenied(ex) && KILL_REFUSAL_REPORTED.compareAndSet(false, true)) {
                log.warn("Could not kill statement {}: the read user needs SELECT ON system.processes", queryId);
            } else {
                log.debug("Could not kill statement {}", queryId, ex);
            }
        }
    }

    /**
     * Carries a failure past the ClickHouse error translation, which it must not get: one the caller's row callback
     * threw, or this class's own refusal of a response.
     */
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
            } catch (QueryCancellation.Cancelled ex) {
                throw ex;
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
        return ClickHouseClients.builder(properties, properties.user(), properties.password()).setMaxConnections(readConnections).build();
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
