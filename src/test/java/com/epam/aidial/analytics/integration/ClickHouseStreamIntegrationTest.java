package com.epam.aidial.analytics.integration;

import com.clickhouse.client.api.ServerException;
import com.clickhouse.client.api.query.QuerySettings;
import com.epam.aidial.analytics.clickhouse.ClickHouseClientWrapper;
import com.epam.aidial.analytics.clickhouse.ClickHouseFailures;
import com.epam.aidial.analytics.exception.ClickHouseQueryException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ClickHouseClientWrapper#stream} against the real server: the guarantees the Flight transport's streaming
 * mode rests on, which no mocked reader can show. A NULL cell survives the read; a failure ClickHouse reports after it
 * has already sent rows ends the read with an error rather than looking like the end of the result; and the kill
 * action stops a statement that is still computing, which dropping its connection would not.
 *
 * <p>Requires a running Docker daemon.
 */
class ClickHouseStreamIntegrationTest extends AbstractClickHouseIntegrationTest {

    /** A statement that computes for seconds before it writes its one row. */
    private static final String SLOW_AGGREGATE = "SELECT sum(sleepEachRow(0.01)) AS s FROM numbers(3000)"
            + " SETTINGS max_block_size = 10, function_sleep_max_microseconds_per_block = 0";

    @Autowired
    private ClickHouseClientWrapper clickHouse;

    @Test
    void streamsEveryRowAndKeepsNullCells() {
        final List<Map<String, Object>> rows = new ArrayList<>();

        clickHouse.stream("SELECT number AS n, if(number % 2 = 0, NULL, toString(number)) AS s FROM numbers(10)",
                settings(), kill -> { }, rows::add);

        assertThat(rows).hasSize(10);
        assertThat(rows.getFirst()).containsEntry("s", null).containsKey("n");
        assertThat(rows.get(1)).containsEntry("s", "1");
    }

    @Test
    void failureAfterRowsOverFixedWidthColumnRaisesRatherThanEnding() {
        assertMidResponseFailureRaises(
                "SELECT number AS n FROM numbers(1000000) WHERE throwIf(number = 300000, 'boom') = 0"
                        + " SETTINGS max_block_size = 1000, max_threads = 1", "n");
    }

    @Test
    void failureAfterRowsOverStringColumnRaisesRatherThanEnding() {
        assertMidResponseFailureRaises(
                "SELECT toString(number) AS s FROM numbers(1000000) WHERE throwIf(number = 300000, 'boom') = 0"
                        + " SETTINGS max_block_size = 1000, max_threads = 1", "s");
    }

    /**
     * A ceiling ClickHouse hits after rows went out still reaches the service with its own code, so the budget can
     * name the ceiling: here {@code max_execution_time}, {@code TIMEOUT_EXCEEDED} (159).
     */
    @Test
    void timeoutAfterRowsKeepsItsClickHouseCode() {
        final QuerySettings settings = settings().serverSetting("max_execution_time", "1");
        final AtomicInteger rows = new AtomicInteger();

        // Fast enough that rows are on the wire long before the second is up; the read then outlasts it.
        final Throwable thrown = assertThatThrownBy(() -> clickHouse.stream("SELECT number FROM numbers(100000000000)",
                settings, kill -> { }, row -> rows.incrementAndGet())).actual();

        assertThat(rows.get()).as("rows arrived before the timeout").isPositive();
        ServerException server = null;
        for (Throwable cause = thrown; cause != null && server == null; cause = cause.getCause()) {
            server = cause instanceof ServerException found ? found : null;
        }
        assertThat(server).as("the ClickHouse error under %s", thrown).isNotNull();
        assertThat(server.getCode()).isEqualTo(159);
    }

    @Test
    void failureThrownByTheRowCallbackPropagatesUntouched() {
        final IllegalArgumentException own = new IllegalArgumentException("the caller's own failure");

        assertThatThrownBy(() -> clickHouse.stream("SELECT number FROM numbers(5)", settings(), kill -> { }, row -> {
            throw own;
        })).isSameAs(own);
    }

    /**
     * A read given up early drops the connection rather than closing the response, whose graceful close would read
     * the rest of the body — here, a result that never ends in practice. So the call returns at once and ClickHouse,
     * meeting the closed connection at its next write, stops the statement. This also pins the reflective abort: were
     * client-v2's response field to move, the fallback close would drain and this call would not return.
     */
    @Test
    void earlyExitDropsTheConnectionInsteadOfReadingTheRest() throws Exception {
        final QuerySettings settings = settings();
        final IllegalStateException stop = new IllegalStateException("the caller gave up");
        final CompletableFuture<Void> stream = CompletableFuture.runAsync(() -> clickHouse.stream(
                "SELECT number, toString(number) AS s FROM numbers(100000000000)", settings, kill -> { }, row -> {
                    throw stop;
                }));

        assertThatThrownBy(() -> stream.get(20, TimeUnit.SECONDS)).hasCause(stop);
        awaitGone(settings.getQueryId());
    }

    @Test
    void killStopsStatementThatIsStillComputing() throws Exception {
        final QuerySettings settings = settings();
        final AtomicReference<Runnable> kill = new AtomicReference<>();
        final CompletableFuture<Void> stream = CompletableFuture.runAsync(
                () -> clickHouse.stream(SLOW_AGGREGATE, settings, kill::set, row -> { }));

        awaitRunning(settings.getQueryId());
        kill.get().run();

        assertThatThrownBy(() -> stream.get(20, TimeUnit.SECONDS)).hasRootCauseInstanceOf(Exception.class);
        assertThat(running(settings.getQueryId())).as("the killed statement is gone").isZero();
    }

    /**
     * The failure raises, every row delivered before it is a real one — the exception text ClickHouse writes into the
     * body is never decoded as rows — and it is not taken for an unreachable replica, which would stop routing to one
     * that answered.
     */
    private void assertMidResponseFailureRaises(String sql, String column) {
        final List<Object> values = new ArrayList<>();

        final Throwable thrown = assertThatThrownBy(
                () -> clickHouse.stream(sql, settings(), kill -> { }, row -> values.add(row.get(column))))
                .isInstanceOf(RuntimeException.class)
                .actual();
        assertThat(values).as("rows arrived before the failure, so it really was mid-response").isNotEmpty();
        assertThat(values).as("only genuine rows reached the caller").allSatisfy(value ->
                assertThat(Long.parseLong(value.toString())).isBetween(0L, 299_999L));
        assertThat(ClickHouseFailures.isConnectFailure(thrown)).as("classified as a connect failure: %s", thrown).isFalse();
        assertThat(thrown).as("a mid-response failure is ClickHouse failing the statement: %s", chain(thrown))
                .isInstanceOf(ClickHouseQueryException.class);
    }

    private static String chain(Throwable thrown) {
        final StringBuilder out = new StringBuilder();
        for (Throwable cause = thrown; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            out.append(" <- ").append(cause.getClass().getName()).append(": ").append(cause.getMessage());
        }
        return out.toString();
    }

    private void awaitGone(String queryId) throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (running(queryId) > 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("statement " + queryId + " still running after its read was abandoned");
            }
            Thread.sleep(100);
        }
    }

    private static QuerySettings settings() {
        return new QuerySettings().setQueryId("adas-query-stream-" + UUID.randomUUID());
    }

    private void awaitRunning(String queryId) throws InterruptedException {
        final long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (running(queryId) == 0) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("statement " + queryId + " never started");
            }
            Thread.sleep(50);
        }
    }

    private long running(String queryId) {
        return Long.parseLong(queryScalar("SELECT count() AS n FROM system.processes WHERE query_id = '" + queryId + "'", "n"));
    }
}
