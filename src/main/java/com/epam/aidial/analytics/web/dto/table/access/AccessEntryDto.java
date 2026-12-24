package com.epam.aidial.analytics.web.dto.table.access;

import com.epam.aidial.analytics.service.table.TableAccessService.RoleEntry;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.web.dto.table.access.AccessEntryBodyDto.SelectorDto;
import com.epam.aidial.analytics.web.dto.table.access.AccessEntryReplacedDto.IneffectiveGrantDto;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** One role's entry on a table, with the table's access generation, its sensitive columns and the entry's report. */
public record AccessEntryDto(
        @Schema(description = "The table's access generation; send it back on PUT") long generation,
        @Schema(description = "The raw provider role, decoded and trimmed") String role,
        @Schema(description = AccessEntryBodyDto.PRIVILEGES) List<String> privileges,
        @Schema(description = AccessEntryBodyDto.ROWS, nullable = true) @JsonInclude(JsonInclude.Include.ALWAYS) RowsDto rows,
        @Schema(description = AccessEntryBodyDto.COLUMNS, nullable = true, oneOf = {String[].class, SelectorDto.class})
        @JsonInclude(JsonInclude.Include.ALWAYS) ColumnPolicy columns,
        @Schema(description = AccessEntriesDto.SENSITIVE_COLUMNS)
        @JsonProperty("sensitive_columns") List<String> sensitiveColumns,
        @Schema(description = IneffectiveGrantDto.DESCRIPTION + " This entry's only.")
        @JsonProperty("ineffective_grants") List<IneffectiveGrantDto> ineffectiveGrants) {

    public static AccessEntryDto of(RoleEntry entry) {
        return new AccessEntryDto(entry.generation(), entry.role(), AccessEntryBodyDto.keys(entry.entry()),
                RowsDto.of(entry.entry().rows()), entry.entry().columns(), entry.sensitiveColumns(),
                IneffectiveGrantDto.of(entry.ineffectiveGrants()));
    }
}
