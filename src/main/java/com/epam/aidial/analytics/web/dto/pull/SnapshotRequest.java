package com.epam.aidial.analytics.web.dto.pull;

import com.epam.aidial.analytics.exception.InvalidRequestParameterException;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Map;

/** A snapshot posted for a run of a {@code pull} pipeline. */
@Schema(description = "One fetched snapshot of a pull pipeline's source")
public record SnapshotRequest(
        @Schema(description = "The `generation` of the declaration the snapshot was fetched under",
                requiredMode = Schema.RequiredMode.REQUIRED, example = "4")
        Long generation,

        @Schema(description = "The source's response body, unchanged. Members the declaration does not name are ignored",
                requiredMode = Schema.RequiredMode.REQUIRED, types = "object",
                additionalProperties = Schema.AdditionalPropertiesValue.TRUE)
        @JsonDeserialize(using = SnapshotDocumentDeserializer.class)
        Map<String, Object> document,

        @Schema(description = "The `digest` of the earlier `pending` (or `held`) answer this fetch confirms", example = "sha256:9f86d0")
        @JsonProperty("confirm_digest") String confirmDigest,

        @Schema(description = "Write the confirmed change in spite of the guards. Needs `confirm_digest` and `REGISTRY_ADMIN`")
        @JsonProperty("approve_held") Boolean approveHeld) {

    public SnapshotRequest {
        requireBoth(generation, document);
        if (Boolean.TRUE.equals(approveHeld) && confirmDigest == null) {
            throw new InvalidRequestParameterException("approve_held needs the confirm_digest of the held run");
        }
    }

    static void requireBoth(Long generation, Map<String, Object> document) {
        if (generation == null) {
            throw new InvalidRequestParameterException("generation is required");
        }
        if (document == null) {
            throw new InvalidRequestParameterException("document is required, as a JSON object");
        }
    }
}
