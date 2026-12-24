package com.epam.aidial.analytics.web.dto.setting;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

/** One allowed source of the {@code pull-sources} setting. */
@Schema(name = "PullSourcePairDto", description = "A source a `pull` pipeline may read")
public record PullSourceDto(
        @Schema(description = "Name of a connection the Enrichment Runner is configured with", example = "dial-core")
        @JsonProperty("connection") String connection,
        @Schema(description = "Path under the connection's base URL: relative, with no leading slash and no query string",
                example = "v1/admin/spending-limits")
        @JsonProperty("path") String path) {
}
