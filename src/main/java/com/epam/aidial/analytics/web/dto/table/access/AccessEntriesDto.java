package com.epam.aidial.analytics.web.dto.table.access;

import com.epam.aidial.analytics.service.table.TableAccessService.AccessEntries;
import com.epam.aidial.analytics.web.dto.table.access.AccessEntryReplacedDto.IneffectiveGrantDto;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Every role's entry on a table, keyed by raw provider role and sorted by it, with the table's access generation, the
 * table's sensitive columns, and every entry's report, grouped by role in the same order.
 */
public record AccessEntriesDto(
        @Schema(description = "The table's access generation; send it back on PUT .../access?role={role}") long generation,
        @Schema(description = "Every role's entry, keyed by raw provider role; an empty object when the table has none")
        Map<String, AccessEntryBodyDto> roles,
        @Schema(description = AccessEntriesDto.SENSITIVE_COLUMNS)
        @JsonProperty("sensitive_columns") List<String> sensitiveColumns,
        @Schema(description = IneffectiveGrantDto.DESCRIPTION + " Every entry's, grouped by role in the order of `roles`.")
        @JsonProperty("ineffective_grants") List<IneffectiveGrantDto> ineffectiveGrants) {

    static final String SENSITIVE_COLUMNS = "Informational: the sorted names a column policy on this table may carry whose "
            + "column is classified sensitive now — this table's own by exposed name and its enrichments' as "
            + "`<enrichment>.<column>` (on an enrichment, its own by exposed name). Shows where an `all` selector or a list "
            + "reaches a sensitive column; it decides nothing. Empty, never absent, when there is none.";

    public static AccessEntriesDto of(AccessEntries entries) {
        final Map<String, AccessEntryBodyDto> roles = new LinkedHashMap<>();
        entries.roles().forEach((role, entry) -> roles.put(role, AccessEntryBodyDto.of(entry)));
        return new AccessEntriesDto(entries.generation(), roles, entries.sensitiveColumns(),
                IneffectiveGrantDto.of(entries.ineffectiveGrants()));
    }
}
