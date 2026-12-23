package com.epam.aidial.analytics.web.dto.setting;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** Body of {@code PUT /v1/settings/pull-sources}. */
@Schema(description = "Pull-sources setting to store")
public record PullSourcesSettingRequestDto(
        @Schema(description = "The allowed sources; an empty list allows none", requiredMode = Schema.RequiredMode.REQUIRED)
        @JsonProperty("sources") List<PullSourceDto> sources) {
}
