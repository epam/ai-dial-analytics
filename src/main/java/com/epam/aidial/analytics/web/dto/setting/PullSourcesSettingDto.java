package com.epam.aidial.analytics.web.dto.setting;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;

/** The stored {@code pull-sources} setting. */
@JsonInclude(JsonInclude.Include.ALWAYS)
@Schema(description = "Stored pull-sources setting")
public record PullSourcesSettingDto(
        @Schema(description = "The allowed sources, in the order written")
        @JsonProperty("sources") List<PullSourceDto> sources,
        @Schema(description = "Time of the last write, ISO-8601", example = "2026-01-01T00:00:00Z")
        @JsonProperty("updated_at") Instant updatedAt,
        @Schema(description = "Principal of the last writer; null when security is disabled", example = "admin", nullable = true)
        @JsonProperty("updated_by") String updatedBy) {
}
