package com.epam.aidial.analytics.web.dto.pull;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** The answers of the snapshot endpoint and of its dry run. */
public final class SnapshotResponses {

    private SnapshotResponses() {
    }

    @Schema(name = "SnapshotCountsDto", description = "What the comparison found")
    public record CountsDto(
            @Schema(description = "Records in the snapshot", example = "120") long records,
            @Schema(description = "Current rows before the run", example = "119") long open,
            @Schema(example = "1") long added,
            @Schema(example = "2") long changed,
            @Schema(description = "Records missing from the snapshot; always 0 in `latest` mode", example = "0") long removed,
            @Schema(description = "Changes left out because the snapshot may be an older view than the table", example = "0")
            long deferred) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "SnapshotResponse", description = "What ADAS decided about a snapshot")
    public record SnapshotResponse(
            @Schema(allowableValues = {"unchanged", "pending", "applied", "mismatched", "held"},
                    description = "`pending`: fetch again after `confirm_after_seconds` and post with this `digest` as "
                            + "`confirm_digest`. `mismatched`: the second fetch showed another change; start over. `held`: "
                            + "a guard stopped the write")
            String outcome,
            @Schema(description = "Identifies the change; present on `pending`, `applied` and `held`") String digest,
            @Schema(description = "Present on `pending`", example = "90")
            @JsonProperty("confirm_after_seconds") Long confirmAfterSeconds,
            @Schema(description = "When the source built the snapshot, if `source.as_of` is declared")
            @JsonProperty("as_of") Instant asOf,
            CountsDto counts,
            @JsonProperty("rows_written") long rowsWritten,
            @Schema(description = "The guards that stopped the write; present on `held`")
            @JsonProperty("held_by") List<String> heldBy,
            @Schema(description = "The run's row in `pull_runs`; present on `applied`, `unchanged` and `held`")
            @JsonProperty("run_id") String runId) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "SnapshotChangeDto", description = "One change a confirmed run would make")
    public record ChangeDto(
            @Schema(allowableValues = {"add", "change", "remove"}) String op,
            @Schema(description = "The record's key columns") Map<String, Object> key,
            @Schema(description = "The stored values of the columns that differ; absent for `add`") Map<String, Object> before,
            @Schema(description = "The snapshot's values of the columns that differ; absent for `remove`")
            Map<String, Object> after) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "SnapshotPreviewResponse", description = "What a confirmed run over the snapshot would do; nothing was written")
    public record SnapshotPreviewResponse(
            @Schema(allowableValues = {"unchanged", "pending", "held"}) String outcome,
            String digest,
            @JsonProperty("as_of") Instant asOf,
            CountsDto counts,
            @JsonProperty("held_by") List<String> heldBy,
            @Schema(description = "The first 100 changes") List<ChangeDto> changes,
            @Schema(description = "Columns left out of `changes` because the caller may not read them")
            @JsonProperty("hidden_columns") List<String> hiddenColumns) {
    }
}
