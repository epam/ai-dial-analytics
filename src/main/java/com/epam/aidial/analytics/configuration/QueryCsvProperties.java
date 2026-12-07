package com.epam.aidial.analytics.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The CSV export endpoints' mode ({@code query.csv.*}). Values are env-driven via {@code application.yml}; descriptions
 * live in {@code docs/configuration.md}.
 *
 * <p>{@code streaming} off is capped mode: the CSV endpoints keep the JSON endpoints' limits and query budget. On, they
 * stream every row as ClickHouse produces it, under {@code streamTimeout} and at most {@code maxConcurrentStreams} at
 * once. The two latter values are checked whether or not streaming is on, so turning it on never reveals a bad value.
 *
 * @param streaming            whether the CSV endpoints stream with no row limit (default false)
 * @param streamTimeout        wall-clock ceiling of a streamed export
 * @param maxConcurrentStreams streamed exports running at once
 */
@ConfigurationProperties(prefix = "query.csv")
public record QueryCsvProperties(boolean streaming, Duration streamTimeout, int maxConcurrentStreams) {

    /** The longest ceiling accepted: {@code flight.stream-timeout}'s, so the two stream ceilings share one rule. */
    private static final Duration LONGEST_STREAM_TIMEOUT = Duration.ofDays(36500);

    public QueryCsvProperties {
        if (streamTimeout == null || streamTimeout.toSeconds() < 1) {
            // ClickHouse reads max_execution_time = 0 as unlimited, so a sub-second ceiling would switch it off.
            throw new IllegalArgumentException("query.csv.stream-timeout (" + streamTimeout + ") must be at least one second;"
                    + " ClickHouse takes max_execution_time=0 as unlimited");
        }
        if (streamTimeout.compareTo(LONGEST_STREAM_TIMEOUT) > 0) {
            throw new IllegalArgumentException("query.csv.stream-timeout (" + streamTimeout + ") must be at most "
                    + LONGEST_STREAM_TIMEOUT.toDays() + " days");
        }
        if (maxConcurrentStreams < 1) {
            throw new IllegalArgumentException("query.csv.max-concurrent-streams (" + maxConcurrentStreams + ") must be at least 1");
        }
    }
}
