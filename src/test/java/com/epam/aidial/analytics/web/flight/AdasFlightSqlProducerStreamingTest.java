package com.epam.aidial.analytics.web.flight;

import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.service.query.StructuredQueryService;
import com.epam.aidial.analytics.service.query.arrow.ArrowAllocators;
import com.epam.aidial.analytics.service.query.model.QueryMode;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.repository.StructuredQueryExecutor;
import com.epam.aidial.analytics.service.query.sql.ResultColumn;
import com.epam.aidial.analytics.service.query.sql.ResultColumnKind;
import com.epam.aidial.analytics.service.query.sql.SqlQueryFrontEnd;
import com.epam.aidial.analytics.service.query.sql.SqlTranslation;
import com.epam.aidial.analytics.web.security.Privilege;
import com.google.protobuf.ByteString;
import org.apache.arrow.flight.FlightProducer.CallContext;
import org.apache.arrow.flight.FlightProducer.ServerStreamListener;
import org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.flight.sql.impl.FlightSql;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * How a streamed result ends, at the producer: a failure after the first batch is an error and never a completion, a
 * cancel stops the stream without either, and a call cancelled before its statement goes out sends no statement — and on
 * every path the concurrency permit comes back.
 */
class AdasFlightSqlProducerStreamingTest {

    private static final String SQL = "SELECT n FROM t";
    private static final List<Map<String, Object>> TWO_ROWS = List.of(Map.of("n", 1L), Map.of("n", 2L));

    private final SqlQueryFrontEnd frontEnd = mock(SqlQueryFrontEnd.class);
    private final StructuredQueryService queryService = mock(StructuredQueryService.class);
    private final FlightProperties properties = new FlightProperties(true, 0, 2, 4194304, 4, 67108864, -1, Duration.ofHours(1));
    private final FlightStreamGate gate = new FlightStreamGate(properties);
    private final AdasFlightSqlProducer producer = new AdasFlightSqlProducer(frontEnd, queryService,
            mock(FlightCatalogStreams.class), properties, gate, new ArrowAllocators(), JsonMapper.builder().build());
    private final ServerStreamListener listener = mock(ServerStreamListener.class);

    AdasFlightSqlProducerStreamingTest() {
        given(frontEnd.plan(anyString(), any(Privilege.class), anyBoolean())).willReturn(new SqlTranslation(
                new StructuredQuery("t", null, QueryMode.ROW, false, null, null, null, null, null),
                List.of(new ResultColumn("n", ResultColumnKind.INT64)), false));
        given(listener.isReady()).willReturn(true);
    }

    @Test
    void everyGroupIsSentThenTheStreamCompletes() {
        streamAnswers(sink -> {
            sink.killer(() -> { });
            sink.batch(TWO_ROWS);
            sink.batch(TWO_ROWS);
        });

        run();

        verify(listener, times(2)).putNext();
        verify(listener).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    @Test
    void failureAfterTheFirstBatchIsAnErrorAndNeverCompletion() {
        streamAnswers(sink -> {
            sink.killer(() -> { });
            sink.batch(TWO_ROWS);
            throw new ClickHouseQueryException("ClickHouse rejected the query", new IllegalStateException("boom"));
        });

        run();

        verify(listener, times(1)).putNext();
        verify(listener).error(any(FlightRuntimeException.class));
        verify(listener, never()).completed();
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    @Test
    void cancelAfterTheFirstBatchSendsNothingMoreAndNoError() {
        final AtomicBoolean cancelled = new AtomicBoolean();
        given(listener.isCancelled()).willAnswer(inv -> cancelled.get());
        streamAnswers(sink -> {
            sink.killer(() -> { });
            sink.batch(TWO_ROWS);
            cancelled.set(true);
            sink.batch(TWO_ROWS);
        });

        run();

        verify(listener, times(1)).putNext();
        verify(listener, never()).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    @Test
    void callCancelledBeforeItsStatementIsSentSendsNoStatement() {
        given(listener.isCancelled()).willReturn(true);
        final AtomicInteger sent = new AtomicInteger();
        streamAnswers(sink -> {
            sink.killer(() -> { });
            sent.incrementAndGet();
        });

        run();

        assertThat(sent.get()).as("the statement went out after the call was cancelled").isZero();
        verify(listener, never()).putNext();
        verify(listener, never()).completed();
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    private interface SinkScript {
        void run(StructuredQueryExecutor.BatchSink sink);
    }

    private void streamAnswers(SinkScript script) {
        willAnswer(inv -> {
            script.run(inv.getArgument(3));
            return null;
        }).given(queryService).stream(any(StructuredQuery.class), eq(properties.streamTimeout()), anyInt(), any());
    }

    private void run() {
        producer.getStreamStatement(FlightSql.TicketStatementQuery.newBuilder()
                .setStatementHandle(ByteString.copyFromUtf8(SQL)).build(), mock(CallContext.class), listener);
    }
}
