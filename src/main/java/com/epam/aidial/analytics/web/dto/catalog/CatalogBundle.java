package com.epam.aidial.analytics.web.dto.catalog;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A catalog bundle: user tables and pipelines in request shape, the names of the system tables that the carried closure
 * reaches, that the selection names, or whose access the bundle carries, and, when exported with {@code include_access}, the
 * covered tables' access entries. A pipeline exported alone, or a table's access exported alone, brings none of its
 * tables in: import finds them on the target. {@code format_version} is raised whenever the shape of any member changes, a new enum value
 * included, so an older ADAS refuses a newer bundle by version rather than by an unknown field.
 */
public record CatalogBundle(
        @Schema(description = "Always `adas-catalog`", example = FORMAT)
        @NotBlank String format,

        @Schema(description = "Bundle shape version", example = "1")
        @JsonProperty("format_version") @NotNull Integer formatVersion,

        @Schema(description = "When the bundle was exported")
        @JsonProperty("exported_at") Instant exportedAt,

        @Schema(description = "Objects an export-everything left out")
        List<@NotNull @Valid SkippedObject> skipped,

        @Schema(description = "System tables, by name, that the carried closure reaches, that the selection names, or "
                + "whose access the bundle carries; a pipeline exported with dependencies false brings none in. Import requires "
                + "each to exist on the target and never creates one or changes its definition",
                example = "[\"dial_usage_log\"]")
        @JsonProperty("required_system_tables") List<@NotBlank String> requiredSystemTables,

        @Schema(description = "User tables, in dependency order")
        List<@NotNull @Valid BundleTable> tables,

        @Schema(description = "Pipelines")
        List<@NotNull @Valid BundlePipeline> pipelines,

        @Schema(description = "Present only when exported with include_access: table -> role -> entry, for every covered "
                + "table, system tables included. A key may name a table the bundle does not carry, which import then "
                + "requires on the target. Imported only with include_access=true")
        Map<String, @NotNull Map<String, @NotNull @Valid BundleAccessEntry>> access) {

    /** A bundle with no {@code access} member. */
    public CatalogBundle(String format, Integer formatVersion, Instant exportedAt, List<SkippedObject> skipped,
            List<String> requiredSystemTables, List<BundleTable> tables, List<BundlePipeline> pipelines) {
        this(format, formatVersion, exportedAt, skipped, requiredSystemTables, tables, pipelines, null);
    }

    /** The {@code format} every bundle carries. */
    public static final String FORMAT = "adas-catalog";

    /**
     * The highest {@code format_version} this build reads and the one it writes. Every export writes it, whatever
     * the bundle holds, so a bundle never claims a version by its content; every lower version still reads.
     *
     * <ul>
     *   <li>{@code 1} — the first shape.</li>
     *   <li>{@code 2} — adds an {@code aggregate} declaration's {@code sql}. A version-1 ADAS refuses a version-2
     *       bundle with the readable newer-format 422 rather than the strict binder's unknown-field 400.</li>
     *   <li>{@code 3} — adds an {@code enrich} transform's {@code route} and the {@code dial_app_route} preset, and a
     *       {@code group} pipeline's {@code advanced.input_token_budget}.</li>
     *   <li>{@code 4} — adds the top-level {@code access} member. No release wrote {@code 3}, but pre-release builds
     *       did, and one version naming one shape keeps their refusal of an {@code access} bundle the readable 422.</li>
     *   <li>{@code 5} — an access entry's {@code columns} also takes a read-column selector, an entry granting
     *       {@code read} always carries {@code columns}, and {@code sensitive} is no privilege key. An earlier
     *       version's {@code access} is not converted (see {@link #ACCESS_SELECTOR_VERSION}).</li>
     * </ul>
     */
    public static final int FORMAT_VERSION = 5;

    /** The first version whose {@code access} member an import reads; an earlier one's is left unbound. */
    public static final int ACCESS_SELECTOR_VERSION = 5;
}
