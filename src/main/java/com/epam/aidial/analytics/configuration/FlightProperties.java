package com.epam.aidial.analytics.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Typed binding for the Arrow Flight SQL endpoint configuration ({@code flight.*}), env-overridable
 * via {@code application.yml}; property descriptions live in {@code docs/configuration.md}.
 *
 * <p>Unlike the other structured-query governance (field validation, the function catalog, join
 * rules), which Flight inherits unchanged, the row ceiling and the wall-clock ceiling are Flight's own.
 * {@code maxRows} replaces the shared 1000-row maximum for this transport, in both directions — it is the
 * implicit bound on a statement that stated no {@code LIMIT} and the largest explicit {@code LIMIT} honoured
 * without a probe. One value, because a configuration allowing an unbounded query more rows than an explicit
 * {@code LIMIT} would punish the client that asked for less. {@link #STREAMING} selects streaming mode: no
 * cap, and rows streamed as ClickHouse produces them. {@code streamTimeout} replaces the query budget's
 * wall-clock ceiling for every Flight statement, in either mode.
 *
 * @param enabled                  whether the gRPC listener starts at all (default false)
 * @param port                     dedicated gRPC port; 0 binds an ephemeral port for tests
 * @param batchRows                flush a record batch at this many rows
 * @param batchMaxBytes            ... or at this much buffered Arrow memory, whichever comes first
 * @param maxConcurrentStreams     cap on concurrently executing doGet streams
 * @param requestMemoryLimitBytes  per-request child-allocator hard bound
 * @param maxRows                  the most rows this transport returns, implicit bound and explicit ceiling;
 *                                 {@link #STREAMING} for none (streaming mode)
 * @param streamTimeout            wall-clock ceiling of every Flight statement, and of a streamed result's
 *                                 wait for a slow client
 */
@ConfigurationProperties(prefix = "flight")
public record FlightProperties(
        boolean enabled,
        int port,
        int batchRows,
        long batchMaxBytes,
        int maxConcurrentStreams,
        long requestMemoryLimitBytes,
        int maxRows,
        Duration streamTimeout) {

    /** The {@code flight.max-rows} value that selects streaming mode: no row cap, rows streamed as produced. */
    public static final int STREAMING = -1;

    /** The longest ceiling a stream's deadline can be computed for, in nanoseconds, without overflowing. */
    private static final Duration LONGEST_STREAM_TIMEOUT = Duration.ofDays(36500);

    public FlightProperties {
        // Integer.MAX_VALUE is refused because capped mode asks for one row more than the cap.
        if (maxRows != STREAMING && maxRows < 1 || maxRows == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("flight.max-rows (" + maxRows + ") must be -1 (streaming) or from 1 to "
                    + (Integer.MAX_VALUE - 1));
        }
        if (streamTimeout == null || streamTimeout.toSeconds() < 1) {
            // ClickHouse reads max_execution_time = 0 as unlimited, so a sub-second ceiling would switch it off.
            throw new IllegalArgumentException("flight.stream-timeout (" + streamTimeout + ") must be at least one second;"
                    + " ClickHouse takes max_execution_time=0 as unlimited");
        }
        if (streamTimeout.compareTo(LONGEST_STREAM_TIMEOUT) > 0) {
            throw new IllegalArgumentException("flight.stream-timeout (" + streamTimeout + ") must be at most "
                    + LONGEST_STREAM_TIMEOUT.toDays() + " days");
        }
    }

    /** Whether {@code flight.max-rows} selects streaming mode. */
    public boolean streaming() {
        return maxRows == STREAMING;
    }
}
