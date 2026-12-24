package com.epam.aidial.analytics.service.pipeline.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * The declaration of a {@code pull} pipeline, stored as authored: an omitted member stays absent, and
 * {@link #withDefaults()} fills it in for the compiled projection and for a run. See
 * {@code openspec/specs/pull-pipeline/spec.md}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record PullSpec(Source source, List<Column> columns, Write write, Guards guards) implements PipelineSpec {

    public static final String MODE_HISTORY = "history";
    public static final String MODE_LATEST = "latest";
    public static final String DEFAULT_CONFIRM_AFTER = "90s";
    public static final int DEFAULT_MAX_CLOSED_PERCENT = 20;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Source(
            String connection,
            String path,
            String records,
            Map<String, Object> expect,
            @JsonProperty("as_of") AsOf asOf,
            @JsonProperty("confirm_after") String confirmAfter) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AsOf(String field, @JsonProperty("max_age") String maxAge) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Column(String column, String source) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Write(String mode, List<String> key, @JsonProperty("changed_at") String changedAt) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Guards(
            @JsonProperty("max_closed_percent") Integer maxClosedPercent,
            @JsonProperty("allow_empty") Boolean allowEmpty) {
    }

    public boolean keepsHistory() {
        return write != null && MODE_HISTORY.equals(write.mode());
    }

    public PullSpec withDefaults() {
        final Source filled = source == null || source.confirmAfter() != null ? source
                : new Source(source.connection(), source.path(), source.records(), source.expect(), source.asOf(),
                        DEFAULT_CONFIRM_AFTER);
        return new PullSpec(filled, columns, write, new Guards(
                guards == null || guards.maxClosedPercent() == null ? DEFAULT_MAX_CLOSED_PERCENT : guards.maxClosedPercent(),
                guards != null && Boolean.TRUE.equals(guards.allowEmpty())));
    }
}
