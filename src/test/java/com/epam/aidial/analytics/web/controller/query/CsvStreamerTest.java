package com.epam.aidial.analytics.web.controller.query;

import com.epam.aidial.analytics.clickhouse.QueryCancellation;
import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import com.epam.aidial.analytics.configuration.QueryCsvProperties;
import com.epam.aidial.analytics.exception.CsvStreamSaturatedException;
import com.epam.aidial.analytics.exception.QueryValidationException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The streaming-mode export around the shared streaming read: its slots, what it writes and when, and how each exit ends
 * the response — an {@code ErrorView} before the first byte, an incomplete response after it — always freeing its slot.
 */
class CsvStreamerTest {

    private static final List<String> COLUMNS = List.of("request_id", "model");

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CsvStreamer streamer = new CsvStreamer(new QueryCsvProperties(true, Duration.ofMinutes(5), 1),
            new CsvResultWriter(new JsonMapperConfiguration().jsonMapper()), meters);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    /** Exports counted as ended incomplete under {@code reason}. */
    private double incomplete(String reason) {
        return meters.find(CsvStreamer.INCOMPLETE_METER).tag("reason", reason).counters().stream().mapToDouble(Counter::count).sum();
    }

    /** Exports counted as ended incomplete, whatever the reason. */
    private double incomplete() {
        return meters.find(CsvStreamer.INCOMPLETE_METER).counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    void successWritesTheHeaderAndEveryGroupThenFreesTheSlot() throws Exception {
        streamer.export(request, response, (timeout, property, groupRows, sink) -> {
            assertThat(timeout).isEqualTo(Duration.ofMinutes(5));
            assertThat(property).isEqualTo("query.csv.stream-timeout");
            assertThat(groupRows).isEqualTo(CsvStreamer.GROUP_ROWS);
            sink.columns(COLUMNS);
            sink.batch(List.of(Map.of("request_id", "r1", "model", "m")));
            sink.batch(List.of(Map.of("request_id", "r2", "model", "m")));
        });

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).isEqualTo("text/csv;charset=UTF-8");
        assertThat(response.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"result.csv\"");
        assertThat(response.getHeader("Content-Length")).isNull();
        assertThat(response.getContentAsString()).isEqualTo("request_id,model\r\nr1,m\r\nr2,m\r\n");
        assertThat(streamer.availableSlots()).isEqualTo(1);
        assertThat(incomplete()).isZero();
    }

    @Test
    void emptyResultIsTheHeaderAlone() throws Exception {
        streamer.export(request, response, (timeout, property, groupRows, sink) -> sink.columns(COLUMNS));

        assertThat(response.getContentAsString()).isEqualTo("request_id,model\r\n");
        assertThat(streamer.availableSlots()).isEqualTo(1);
    }

    @Test
    void failureBeforeTheFirstGroupWritesNothingAndPropagatesForTheErrorView() {
        final QueryValidationException failure = new QueryValidationException("unknown field");

        assertThatThrownBy(() -> streamer.export(request, response, (timeout, property, groupRows, sink) -> {
            sink.columns(COLUMNS);
            throw failure;
        })).isSameAs(failure);

        assertThat(response.isCommitted()).isFalse();
        assertThat(response.getContentType()).isNull();
        assertThat(response.getContentAsByteArray()).isEmpty();
        assertThat(request.getAttribute(CsvStreamer.END_INCOMPLETE)).isNull();
        assertThat(streamer.availableSlots()).isEqualTo(1);
        assertThat(incomplete()).isZero();
    }

    /** Nothing is thrown, so no exception resolver writes into the response; the mark has the filter end it incomplete. */
    @Test
    void failureAfterTheFirstGroupMarksTheResponseToEndIncomplete() throws Exception {
        streamer.export(request, response, (timeout, property, groupRows, sink) -> {
            sink.columns(COLUMNS);
            sink.batch(List.of(Map.of("request_id", "r1", "model", "m")));
            throw new IllegalStateException("ClickHouse failed partway");
        });

        assertThat(request.getAttribute(CsvStreamer.END_INCOMPLETE)).isEqualTo(Boolean.TRUE);
        assertThat(response.getContentAsString()).isEqualTo("request_id,model\r\nr1,m\r\n");
        assertThat(streamer.availableSlots()).isEqualTo(1);
        assertThat(incomplete("failure")).isEqualTo(1.0);
        assertThat(incomplete("client")).isZero();
    }

    @Test
    void errorAfterTheFirstGroupMarksTheResponseToEndIncompleteAndReturns() throws Exception {
        streamer.export(request, response, (timeout, property, groupRows, sink) -> {
            sink.columns(COLUMNS);
            sink.batch(List.of(Map.of("request_id", "r1", "model", "m")));
            throw new OutOfMemoryError("rendering a group");
        });

        assertThat(request.getAttribute(CsvStreamer.END_INCOMPLETE)).isEqualTo(Boolean.TRUE);
        assertThat(response.getContentAsString()).isEqualTo("request_id,model\r\nr1,m\r\n");
        assertThat(streamer.availableSlots()).isEqualTo(1);
    }

    @Test
    void clientGoneCancelsTheStatementsAndMarksTheResponseToEndIncomplete() {
        final MockHttpServletResponse gone = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                return new ServletOutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("Broken pipe");
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener listener) {
                    }
                };
            }
        };
        final AtomicReference<QueryCancellation> bound = new AtomicReference<>();

        streamer.export(request, gone, (timeout, property, groupRows, sink) -> {
            bound.set(QueryCancellation.current().orElseThrow());
            sink.columns(COLUMNS);
            sink.batch(List.of(Map.of("request_id", "r1", "model", "m")));
        });

        assertThat(bound.get().cancelled()).isTrue();
        assertThat(request.getAttribute(CsvStreamer.END_INCOMPLETE)).isEqualTo(Boolean.TRUE);
        assertThat(streamer.availableSlots()).isEqualTo(1);
        assertThat(incomplete("client")).isEqualTo(1.0);
        assertThat(incomplete("failure")).isZero();
    }

    @Test
    void requestPastTheLimitIsRefusedBeforeItsStatementRuns() throws Exception {
        final AtomicReference<Boolean> innerRan = new AtomicReference<>(false);

        streamer.export(request, response, (timeout, property, groupRows, sink) -> {
            assertThat(streamer.availableSlots()).isZero();
            assertThatThrownBy(() -> streamer.export(new MockHttpServletRequest(), new MockHttpServletResponse(),
                    (t, p, g, s) -> innerRan.set(true)))
                    .isInstanceOf(CsvStreamSaturatedException.class)
                    .hasMessageContaining("query.csv.max-concurrent-streams");
            sink.columns(COLUMNS);
        });

        assertThat(innerRan.get()).isFalse();
        assertThat(streamer.availableSlots()).isEqualTo(1);
    }
}
