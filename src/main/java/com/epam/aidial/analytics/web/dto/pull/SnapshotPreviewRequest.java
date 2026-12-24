package com.epam.aidial.analytics.web.dto.pull;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Map;

/** A snapshot posted for a dry run of a {@code pull} pipeline. */
@Schema(description = "One fetched snapshot to try against a pull pipeline's table")
public record SnapshotPreviewRequest(
        @Schema(description = "The `generation` of the declaration the snapshot was fetched under",
                requiredMode = Schema.RequiredMode.REQUIRED, example = "4")
        Long generation,

        @Schema(description = "The source's response body, unchanged", requiredMode = Schema.RequiredMode.REQUIRED,
                types = "object", additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
        @JsonDeserialize(using = SnapshotDocumentDeserializer.class)
        Map<String, Object> document) {

    public SnapshotPreviewRequest {
        SnapshotRequest.requireBoth(generation, document);
    }
}
