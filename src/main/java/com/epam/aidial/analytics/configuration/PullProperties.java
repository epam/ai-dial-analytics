package com.epam.aidial.analytics.configuration;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/** The limits of one snapshot of a {@code pull} pipeline ({@code openspec/specs/pull-pipeline/spec.md}). */
@Validated
@ConfigurationProperties(prefix = "pull")
public record PullProperties(@Min(1) int maxRecords, @NotNull DataSize maxRequestBytes) {

    /** A body is held in one byte array, which cannot be larger. */
    private static final DataSize MAX_REQUEST_BYTES = DataSize.ofGigabytes(1);

    public PullProperties {
        if (maxRequestBytes != null
                && (maxRequestBytes.toBytes() < 1 || maxRequestBytes.compareTo(MAX_REQUEST_BYTES) > 0)) {
            throw new IllegalArgumentException("pull.max-request-bytes (" + maxRequestBytes + ") must be from 1B to 1GB");
        }
    }
}
