package com.epam.aidial.analytics.configuration;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The group sizing of the shared streaming read that Flight SQL streaming and streamed CSV exports use
 * ({@code query.stream.*}). Values are env-driven via {@code application.yml}; descriptions live in
 * {@code docs/configuration.md}, behaviour in {@code openspec/specs/flight-sql-endpoint/spec.md} and
 * {@code openspec/specs/query-csv-export/spec.md}.
 *
 * @param groupMaxBytes         the estimated size at which a group ends before its row bound; an estimate, not the bytes sent
 * @param rebuiltGroupStartRows the most rows of a group of a statement projecting a rebuilt body, until a group's completed
 *                              bodies have been measured
 */
@Validated
@ConfigurationProperties(prefix = "query.stream")
public record QueryStreamProperties(
        @Min(1) @DefaultValue("" + QueryStreamProperties.DEFAULT_GROUP_MAX_BYTES) long groupMaxBytes,
        @Min(1) @DefaultValue("" + QueryStreamProperties.DEFAULT_REBUILT_GROUP_START_ROWS) int rebuiltGroupStartRows) {

    /** 8 MiB. */
    public static final long DEFAULT_GROUP_MAX_BYTES = 8L << 20;

    public static final int DEFAULT_REBUILT_GROUP_START_ROWS = 16;

    /** The defaults as an instance, for tests that build the streaming read by hand. */
    public static final QueryStreamProperties DEFAULTS = new QueryStreamProperties(DEFAULT_GROUP_MAX_BYTES, DEFAULT_REBUILT_GROUP_START_ROWS);
}
