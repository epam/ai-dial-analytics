package com.epam.aidial.analytics.web.flight;

import com.epam.aidial.analytics.configuration.FlightProperties;
import com.epam.aidial.analytics.exception.QueryBudgetExceededException;
import org.apache.arrow.flight.FlightProducer.ServerStreamListener;
import org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.flight.FlightStatusCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * The parts of the Flight transport's streaming mode that need no server: the configuration it is selected and bounded
 * by, and the wait before each send, which polls because a producer that blocks the gRPC call receives no ready callback.
 */
class FlightStreamingTest {

    private static final Duration HOUR = Duration.ofHours(1);

    @Test
    void minusOneSelectsStreamingModeAndPositiveCapDoesNot() {
        assertThat(properties(-1, HOUR).streaming()).isTrue();
        assertThat(properties(10000, HOUR).streaming()).isFalse();
    }

    @Test
    void rowCeilingOfZeroOrBelowMinusOneFailsNamingTheProperty() {
        for (final int invalid : new int[] {0, -2}) {
            assertThatThrownBy(() -> properties(invalid, HOUR))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("flight.max-rows");
        }
    }

    @Test
    void subSecondStreamTimeoutFailsNamingTheProperty() {
        assertThatThrownBy(() -> properties(-1, Duration.ofMillis(500)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("flight.stream-timeout");
    }

    @Test
    void waitReturnsOnceTheClientIsReady() {
        final ServerStreamListener listener = mock(ServerStreamListener.class);
        given(listener.isReady()).willReturn(false, false, true);

        AdasFlightSqlProducer.awaitReady(listener, () -> false, deadlineIn(HOUR), HOUR, HOUR);
    }

    @Test
    void waitStopsWhenTheCallIsCancelled() {
        final ServerStreamListener listener = mock(ServerStreamListener.class);
        given(listener.isReady()).willReturn(false);
        given(listener.isCancelled()).willReturn(false, true);

        assertThatThrownBy(() -> AdasFlightSqlProducer.awaitReady(listener, () -> false, deadlineIn(HOUR), HOUR, HOUR))
                .isInstanceOf(AdasFlightSqlProducer.StreamCancelled.class);
    }

    @Test
    void waitStopsWhenTheContextReportsCancelEvenIfTheClientLooksReady() {
        final ServerStreamListener listener = mock(ServerStreamListener.class);
        given(listener.isReady()).willReturn(true);

        assertThatThrownBy(() -> AdasFlightSqlProducer.awaitReady(listener, () -> true, deadlineIn(HOUR), HOUR, HOUR))
                .isInstanceOf(AdasFlightSqlProducer.StreamCancelled.class);
    }

    @Test
    void waitPastTheDeadlineIsTheFlightTimeout() {
        final ServerStreamListener listener = mock(ServerStreamListener.class);
        given(listener.isReady()).willReturn(false);

        assertThatThrownBy(() -> AdasFlightSqlProducer.awaitReady(
                listener, () -> false, deadlineIn(Duration.ofMillis(30)), Duration.ofSeconds(1), HOUR))
                .isInstanceOf(QueryBudgetExceededException.class)
                .hasMessageContaining("flight.stream-timeout");
    }

    /** A client that takes nothing for the wait loses its stream long before the stream's own deadline. */
    @Test
    void clientThatReadsNothingForTheWaitLosesItsStream() {
        final ServerStreamListener listener = mock(ServerStreamListener.class);
        given(listener.isReady()).willReturn(false);

        assertThatThrownBy(() -> AdasFlightSqlProducer.awaitReady(
                listener, () -> false, deadlineIn(HOUR), HOUR, Duration.ofMillis(30)))
                .isInstanceOfSatisfying(FlightRuntimeException.class,
                        ex -> assertThat(ex.status().code()).isEqualTo(FlightStatusCode.TIMED_OUT))
                .hasMessageContaining("read nothing");
    }

    @Test
    void theClientWaitSitsBelowTheClickHouseSendTimeout() {
        assertThat(AdasFlightSqlProducer.CLIENT_WAIT).isEqualTo(Duration.ofSeconds(20)).isLessThan(Duration.ofSeconds(30));
    }

    /** Values that pass a lower-bound check and would then overflow on every statement. */
    @Test
    void rowCeilingAndStreamTimeoutTooLargeToComputeWithFailStartup() {
        assertThatThrownBy(() -> properties(Integer.MAX_VALUE, HOUR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("flight.max-rows");
        assertThatThrownBy(() -> properties(-1, Duration.ofDays(1_000_000)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("flight.stream-timeout");
    }

    private static long deadlineIn(Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    private static FlightProperties properties(int maxRows, Duration streamTimeout) {
        return new FlightProperties(true, 0, 1024, 4194304, 4, 67108864, maxRows, streamTimeout);
    }
}
