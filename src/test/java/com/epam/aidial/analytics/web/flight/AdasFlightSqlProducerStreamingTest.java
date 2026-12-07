package com.epam.aidial.analytics.web.flight;

import com.epam.aidial.analytics.clickhouse.QueryCancellation;
import com.epam.aidial.analytics.configuration.FlightProperties;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import com.epam.aidial.analytics.exception.ClickHouseUnavailableException;
import com.epam.aidial.analytics.service.query.StructuredQueryService;
import com.epam.aidial.analytics.service.query.arrow.ArrowAllocators;
import com.epam.aidial.analytics.service.query.model.QueryMode;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.service.query.repository.QueryResultPage;
import com.epam.aidial.analytics.service.query.repository.StructuredQueryExecutor;
import com.epam.aidial.analytics.service.query.sql.ResultColumn;
import com.epam.aidial.analytics.service.query.sql.ResultColumnKind;
import com.epam.aidial.analytics.service.query.sql.SqlQueryFrontEnd;
import com.epam.aidial.analytics.service.query.sql.SqlTranslation;
import com.epam.aidial.analytics.web.security.Privilege;
import com.google.protobuf.ByteString;
import io.grpc.Context;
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
 * How a Flight statement ends, at the producer: a streamed result's failure after the first batch is an error and never
 * a completion, a cancel stops the statement without either, in streaming and in capped mode — and on every path the
 * concurrency permit comes back.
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
    private final FlightProperties capped = new FlightProperties(true, 0, 2, 4194304, 4, 67108864, 10000, Duration.ofHours(1));
    private final FlightStreamGate cappedGate = new FlightStreamGate(capped);
    private final AdasFlightSqlProducer cappedProducer = new AdasFlightSqlProducer(frontEnd, queryService,
            mock(FlightCatalogStreams.class), capped, cappedGate, new ArrowAllocators(), JsonMapper.builder().build());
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
            sink.batch(TWO_ROWS);
            sink.batch(TWO_ROWS);
        });

        run(producer);

        verify(listener, times(2)).putNext();
        verify(listener).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    @Test
    void failureAfterTheFirstBatchIsAnErrorAndNeverCompletion() {
        streamAnswers(sink -> {
            sink.batch(TWO_ROWS);
            throw new ClickHouseQueryException("ClickHouse rejected the query", new IllegalStateException("boom"));
        });

        run(producer);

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
            sink.batch(TWO_ROWS);
            cancelled.set(true);
            sink.batch(TWO_ROWS);
        });

        run(producer);

        verify(listener, times(1)).putNext();
        verify(listener, never()).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    /**
     * The cancel as gRPC delivers it while the producer blocks the call's thread: through the call's context. It marks
     * the cancellation the statements run under, which is what stops them in ClickHouse, and ends the stream quietly.
     */
    @Test
    void cancelThroughTheGrpcContextCancelsTheStatementsAndEndsTheStreamQuietly() {
        final Context.CancellableContext call = Context.current().withCancellation();
        streamAnswers(sink -> {
            sink.batch(TWO_ROWS);
            assertThat(QueryCancellation.current().orElseThrow().cancelled()).isFalse();
            call.cancel(null);
            assertThat(QueryCancellation.current().orElseThrow().cancelled()).isTrue();
            sink.batch(TWO_ROWS);
        });

        call.run(() -> run(producer));

        verify(listener, times(1)).putNext();
        verify(listener, never()).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    /** A call cancelled before its statement goes out runs under a cancellation already cancelled, which refuses it. */
    @Test
    void callCancelledBeforeItsStatementIsSentRunsUnderCancelledCancellation() {
        final Context.CancellableContext call = Context.current().withCancellation();
        call.cancel(null);
        final AtomicBoolean cancelledAtStart = new AtomicBoolean();
        streamAnswers(sink -> {
            cancelledAtStart.set(QueryCancellation.current().orElseThrow().cancelled());
            throw new IllegalStateException("the statement was refused");
        });

        call.run(() -> run(producer));

        assertThat(cancelledAtStart).isTrue();
        verify(listener, never()).putNext();
        verify(listener, never()).completed();
        verify(listener, never()).error(any());
        assertThat(gate.availablePermits()).isEqualTo(4);
    }

    /** Capped mode asks for one row more than the cap, under the Flight ceiling, with the call's cancellation bound. */
    @Test
    void cappedStatementRunsUnderTheCapPlusOneProbeRowAndTheCallsCancellation() {
        final AtomicBoolean bound = new AtomicBoolean();
        given(queryService.execute(any(StructuredQuery.class), eq(10001), eq(capped.streamTimeout()))).willAnswer(inv -> {
            bound.set(QueryCancellation.current().isPresent());
            return new QueryResultPage(List.of("n"), TWO_ROWS, null);
        });

        run(cappedProducer);

        assertThat(bound).isTrue();
        verify(listener).putNext();
        verify(listener).completed();
        assertThat(cappedGate.availablePermits()).isEqualTo(4);
    }

    @Test
    void cappedStatementCancelledThroughTheGrpcContextEndsQuietly() {
        final Context.CancellableContext call = Context.current().withCancellation();
        given(queryService.execute(any(StructuredQuery.class), eq(10001), eq(capped.streamTimeout()))).willAnswer(inv -> {
            call.cancel(null);
            assertThat(QueryCancellation.current().orElseThrow().cancelled()).isTrue();
            throw new ClickHouseUnavailableException("ClickHouse is unreachable", new IllegalStateException("killed"));
        });

        call.run(() -> run(cappedProducer));

        verify(listener, never()).putNext();
        verify(listener, never()).completed();
        verify(listener, never()).error(any());
        assertThat(cappedGate.availablePermits()).isEqualTo(4);
    }

    private interface SinkScript {
        void run(StructuredQueryExecutor.BatchSink sink);
    }

    private void streamAnswers(SinkScript script) {
        willAnswer(inv -> {
            script.run(inv.getArgument(4));
            return null;
        }).given(queryService).stream(any(StructuredQuery.class), eq(properties.streamTimeout()), eq("flight.stream-timeout"), anyInt(), any());
    }

    private void run(AdasFlightSqlProducer target) {
        target.getStreamStatement(FlightSql.TicketStatementQuery.newBuilder()
                .setStatementHandle(ByteString.copyFromUtf8(SQL)).build(), mock(CallContext.class), listener);
    }
}
