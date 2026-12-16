package com.epam.aidial.analytics.web.dto.table.access;

import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.web.dto.StrictStringListDeserializer;
import com.epam.aidial.analytics.web.dto.table.access.AccessEntryBodyDto.SelectorDto;
import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.List;

/**
 * A {@code PUT /v1/tables/{name}/access?role={role}} body: the role's whole new entry and the generation the client read.
 * An absent or {@code null} {@code privileges} means none; an absent {@code rows} or {@code columns} means {@code null}.
 * {@code generation} binds any JSON value and is judged by the service ({@code 422} unless an integer, {@code 409
 * access_conflict} when the role changed after it); every item of {@code privileges} and of a {@code columns} list must
 * be a JSON string, and a {@code columns} object takes a string {@code selector} only.
 */
public record PutAccessEntryRequest(
        @Schema(description = "The access generation last read from GET .../access or .../access?role={role}; required, an "
                + "integer. Refused 409 access_conflict when above the table's or older than this role's last change, "
                + "unless the entry sent equals the stored one.", types = "integer", format = "int64")
        JsonNode generation,
        @Schema(description = "The privileges to hold: a subset of get, read, write and modify. Absent or null "
                + "means none. `*` takes only get and read; a system table takes no write or modify; an "
                + "enrichment takes only write and modify.", types = {"array", "null"})
        @JsonDeserialize(using = StrictStringListDeserializer.class) List<String> privileges,
        @Schema(description = "The role's row policy as `filter` or `where`; absent or null for none", nullable = true)
        RowsDto rows,
        @Schema(description = "The role's read-column policy: `{\"selector\": \"all\"}`, `{\"selector\": \"non_sensitive\"}` "
                + "or a non-empty list of exposed column names of this table and `<enrichment>.<column>` for its "
                + "enrichments' columns. Required on an entry carrying `read`; on any other entry, absent or null leaves the "
                + "role's mapped default in force.", nullable = true, oneOf = {String[].class, SelectorDto.class})
        ColumnPolicy columns) {}
