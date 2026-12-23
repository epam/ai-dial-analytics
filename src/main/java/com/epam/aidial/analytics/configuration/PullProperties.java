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
}
