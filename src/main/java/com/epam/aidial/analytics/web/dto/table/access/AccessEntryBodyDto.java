package com.epam.aidial.analytics.web.dto.table.access;

import com.epam.aidial.analytics.service.table.TableAccessService.AccessEntry;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.service.table.grant.PrivilegeScope;
import com.epam.aidial.analytics.web.security.Privilege;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.List;

/** One role's entry as stored, a member of {@code roles} in {@link AccessEntriesDto}. */
public record AccessEntryBodyDto(
        @Schema(description = AccessEntryBodyDto.PRIVILEGES) List<String> privileges,
        @Schema(description = AccessEntryBodyDto.ROWS, nullable = true) @JsonInclude(JsonInclude.Include.ALWAYS) RowsDto rows,
        @Schema(description = AccessEntryBodyDto.COLUMNS, nullable = true, oneOf = {String[].class, SelectorDto.class})
        @JsonInclude(JsonInclude.Include.ALWAYS) ColumnPolicy columns) {

    static final String PRIVILEGES = "The privileges the role holds on this table, in the order get, read, write, modify. "
            + "Implication is derived when a check runs and never written here.";

    static final String ROWS = "The role's row policy as a `filter`, or null for none.";

    static final String COLUMNS = "The role's read-column policy: `{\"selector\": \"all\"}`, `{\"selector\": "
            + "\"non_sensitive\"}` (evaluated against the current classification on every request), or a sorted list of "
            + "exposed column names of this table and `<enrichment>.<column>` for its enrichments' columns. It replaces the "
            + "role's mapped default on this table; null leaves that default in force, and is never stored on an entry "
            + "carrying `read`.";

    /** The selector alternative of {@code columns}, for the OpenAPI document. */
    @Schema(name = "ColumnSelector")
    public record SelectorDto(@Schema(allowableValues = {ColumnPolicy.ALL, ColumnPolicy.NON_SENSITIVE}) String selector) {}

    public static AccessEntryBodyDto of(AccessEntry entry) {
        return of(entry, false);
    }

    /**
     * {@code entry} as recorded at a revision, carrying the retired {@code sensitive} key, after {@code read}, when the
     * revision recorded the role in the retired clearance list.
     */
    public static AccessEntryBodyDto of(AccessEntry entry, boolean legacySensitive) {
        final List<String> keys = new ArrayList<>(keys(entry));
        if (legacySensitive) {
            keys.add(entry.privileges().stream().filter(privilege -> privilege == Privilege.TABLE_GET
                    || privilege == Privilege.TABLE_READ).toList().size(), "sensitive");
        }
        return new AccessEntryBodyDto(List.copyOf(keys), RowsDto.of(entry.rows()), entry.columns());
    }

    static List<String> keys(AccessEntry entry) {
        return entry.privileges().stream().map(PrivilegeScope::grantKey).toList();
    }
}
