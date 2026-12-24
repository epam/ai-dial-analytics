package com.epam.aidial.analytics.web.dto.pipeline;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.Map;

/** The members of a {@code pull} declaration, in requests and responses alike. */
public final class PullMembers {

    private PullMembers() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "The JSON document a `pull` pipeline reads. The Enrichment Runner fetches it; ADAS never calls it.")
    public record PullSourceDto(
            @Schema(description = "Name of a connection the Enrichment Runner is configured with. The pair with `path` must be "
                    + "listed in the `pull-sources` setting before the pipeline is armed.", example = "dial-core")
            String connection,

            @Schema(description = "Path under the connection's base URL: relative, with no leading slash and no query string",
                    example = "v1/admin/spending-limits")
            String path,

            @Schema(description = "Member of the document that holds the array of records; member names joined by dots",
                    example = "budgets")
            String records,

            @Schema(description = "Members the document must carry with exactly these values, such as its format version. A "
                    + "snapshot that differs is refused.", example = "{\"formatVersion\": 1}")
            Map<String, Object> expect,

            @Schema(description = "Where the document says when it was built, and how old it may be")
            @JsonProperty("as_of") PullAsOfDto asOf,

            @Schema(description = "How long to wait before the second fetch that confirms a change: a whole number followed by "
                    + "`s`, `m` or `h`; `90s` when omitted", example = "90s")
            @JsonProperty("confirm_after") String confirmAfter) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "The document's own timestamp")
    public record PullAsOfDto(
            @Schema(description = "Member holding an ISO-8601 time", example = "configBuiltAt")
            String field,

            @Schema(description = "The most this time may differ from the current one: a whole number followed by `s`, `m` or `h`",
                    example = "3m")
            @JsonProperty("max_age") String maxAge) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "One target column and the member of a record it is copied from")
    public record PullColumnDto(
            @Schema(description = "Target column", example = "limit_month")
            String column,

            @Schema(description = "Member of the record; member names joined by dots", example = "limits.month")
            String source) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "How records become rows")
    public record PullWriteDto(
            @Schema(description = "`history` keeps every version of a record with `valid_from` and `valid_to`; `latest` keeps one "
                    + "row per key", allowableValues = {"history", "latest"}, example = "history")
            String mode,

            @Schema(description = "Target columns that identify a record. The target's `ordering_key` is this list, followed by "
                    + "`valid_from` in `history` mode.", example = "[\"id\", \"origin\"]")
            List<String> key,

            @Schema(description = "Member of the record holding the time of its last edit, used as the start of a version "
                    + "(`history` only)", example = "updatedAt")
            @JsonProperty("changed_at") String changedAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "Limits past which a confirmed change is held until an administrator approves it")
    public record PullGuardsDto(
            @Schema(description = "The largest share of current rows one run may close, 0 to 100; `20` when omitted", example = "20")
            @JsonProperty("max_closed_percent") Integer maxClosedPercent,

            @Schema(description = "Whether an empty snapshot over a filled table is written; `false` when omitted", example = "false")
            @JsonProperty("allow_empty") Boolean allowEmpty) {
    }
}
