package com.epam.aidial.analytics.web.controller.query;

import com.epam.aidial.analytics.clickhouse.QueryCancellation;
import com.epam.aidial.analytics.configuration.QueryCsvProperties;
import com.epam.aidial.analytics.exception.CsvStreamSaturatedException;
import com.epam.aidial.analytics.observability.SqlLog;
import com.epam.aidial.analytics.service.query.repository.StructuredQueryExecutor;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * The CSV endpoints' streaming mode ({@code query.csv.streaming=true}): runs a statement through the shared streaming
 * read on the request thread and writes each group of rows as CSV records to the response as ClickHouse produces them.
 * The blocking write is the backpressure: while it blocks, nothing more is read from ClickHouse.
 *
 * <p><b>Slots.</b> At most {@code query.csv.max-concurrent-streams} exports run at once, counted apart from Flight's. A
 * request past the limit is refused at once with {@link CsvStreamSaturatedException}; a slot is released on every exit.
 *
 * <p><b>Before the first byte</b> nothing is written, not even the status or headers, so a failure there leaves as the
 * usual {@code ErrorView}. <b>After it</b> the response cannot become one: the export marks the request
 * {@link #END_INCOMPLETE}, counts it on {@link #INCOMPLETE_METER}, logs the failure and returns, so no exception
 * resolver sees it and nothing is appended, and
 * {@link CsvIncompleteResponseFilter} then has the container close the connection without completing the response.
 *
 * <p><b>Client gone.</b> A blocking servlet write is the only way the request thread learns that its client left, so a
 * write that fails stops the export there: every ClickHouse statement of the export is killed by its query id
 * ({@link QueryCancellation}), and nothing is reported. A client that stops reading loses the export when the blocked
 * write times out: Tomcat's connection timeout, 60 seconds by default. ClickHouse's 30-second send timeout drops the
 * statement sooner, but the thread blocked in the write learns that only when the write ends.
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "query.csv", name = "streaming", havingValue = "true")
class CsvStreamer {

    /**
     * The most rows in a group: Flight's default batch size, so the per-group rebuild bounds read alike on both surfaces.
     * The shared streaming read ends a group sooner at its estimated byte cap.
     */
    static final int GROUP_ROWS = 1024;

    /** The property a streamed export's time-ceiling refusal names. */
    static final String TIMEOUT_PROPERTY = "query.csv.stream-timeout";

    /** The request attribute that marks a response which failed after its first byte and must end incomplete. */
    static final String END_INCOMPLETE = CsvStreamer.class.getName() + ".END_INCOMPLETE";

    /**
     * Counts the exports that ended incomplete after their first byte, which the access log and the request metrics record
     * as a 200; tagged {@code reason}: {@code client} when the client left or stopped reading, {@code failure} otherwise.
     */
    static final String INCOMPLETE_METER = "query.csv.stream.incomplete";

    private final QueryCsvProperties properties;
    private final CsvResultWriter writer;
    private final MeterRegistry registry;
    private final Semaphore slots;

    CsvStreamer(QueryCsvProperties properties, CsvResultWriter writer, MeterRegistry registry) {
        this.properties = properties;
        this.writer = writer;
        this.registry = registry;
        this.slots = new Semaphore(properties.maxConcurrentStreams());
    }

    /** The streaming read of one request's statement, handed the export's ceiling, group size and sink. */
    @FunctionalInterface
    interface Statement {
        void stream(Duration timeout, String timeoutProperty, int groupRows, StructuredQueryExecutor.BatchSink sink);
    }

    /**
     * Streams {@code statement}'s rows to {@code response} as CSV, holding a slot until it ends. A failure before the
     * first byte is thrown, for the {@code ErrorView}; one after it marks {@code request} {@link #END_INCOMPLETE} instead.
     *
     * @throws CsvStreamSaturatedException when every slot is taken; nothing was sent to ClickHouse
     */
    void export(HttpServletRequest request, HttpServletResponse response, Statement statement) {
        if (!slots.tryAcquire()) {
            throw new CsvStreamSaturatedException("every streamed CSV export slot (query.csv.max-concurrent-streams = "
                    + properties.maxConcurrentStreams() + ") is taken; retry once a running export ends");
        }
        final QueryCancellation cancellation = new QueryCancellation();
        final Sink sink = new Sink(response, cancellation);
        try {
            QueryCancellation.within(cancellation, () -> {
                statement.stream(properties.streamTimeout(), TIMEOUT_PROPERTY, GROUP_ROWS, sink);
                return null;
            });
            sink.finish();
            log.debug("CSV export completed: {} row(s)", sink.rows);
        } catch (RuntimeException | Error e) {
            if (!sink.started) {
                throw e;
            }
            // Marked before anything else, so the response ends incomplete even if the meter or the logging below fails.
            request.setAttribute(END_INCOMPLETE, Boolean.TRUE);
            Counter.builder(INCOMPLETE_METER).tag("reason", sink.clientGone ? "client" : "failure").register(registry).increment();
            if (sink.clientGone) {
                log.debug("CSV export ended by its client after {} row(s)", sink.rows);
            } else if (e instanceof Error) {
                // Logged whole, once, and not rethrown: the response ends incomplete either way, and a rethrown Error
                // would only be logged again on its way out.
                log.error("CSV export failed after {} row(s)", sink.rows, e);
            } else {
                // The type on the class logger; the message only on the SQL logger, because a translation or ClickHouse
                // failure message can quote the client's statement, literals included. A warning, because the access log
                // and the request metrics record this response as a 200. It includes an export that ClickHouse dropped
                // because its client took a group of rows too slowly.
                log.warn("CSV export failed after {} row(s): {}", sink.rows, e.getClass().getSimpleName());
                SqlLog.LOG.debug("CSV export failed: {}", e.getMessage());
            }
        } finally {
            slots.release();
        }
    }

    /** Slots currently free; for tests asserting that every exit releases its slot. */
    int availableSlots() {
        return slots.availablePermits();
    }

    /** Writes the response: nothing until the first group or the end of the statement, then the header and each group. */
    private final class Sink implements StructuredQueryExecutor.BatchSink {

        private final HttpServletResponse response;
        private final QueryCancellation cancellation;
        private List<String> columns;
        private boolean started;
        private boolean clientGone;
        private long rows;

        private Sink(HttpServletResponse response, QueryCancellation cancellation) {
            this.response = response;
            this.cancellation = cancellation;
        }

        @Override
        public void columns(List<String> names) {
            columns = names;
        }

        @Override
        public void batch(List<Map<String, Object>> group) {
            // Rendered whole before anything is written, so a cell that fails to render sends no part of its group.
            write(writer.write(columns, group, !started));
            rows += group.size();
        }

        /** The end of the statement: a result with no rows is the header record alone. */
        void finish() {
            if (!started) {
                write(writer.write(columns, List.of(), true));
            }
        }

        private void write(byte[] records) {
            if (!started) {
                started = true;
                response.setStatus(HttpServletResponse.SC_OK);
                response.setContentType(QueryCsvController.TEXT_CSV.toString());
                response.setHeader(HttpHeaders.CONTENT_DISPOSITION, QueryCsvController.CONTENT_DISPOSITION);
            }
            try {
                response.getOutputStream().write(records);
                response.getOutputStream().flush();
            } catch (IOException e) {
                // The client went away (or stopped reading past the write timeout): stop every statement of the export.
                clientGone = true;
                cancellation.cancel();
                throw new UncheckedIOException(e);
            }
        }
    }
}
