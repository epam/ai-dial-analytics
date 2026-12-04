-- Catalog rows for the dial_usage_log mcp_outcome and mcp_error_code columns added by clickhouse/V21; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'mcp_outcome', 'mcp_outcome', 'string', NULL, TRUE,
        'Outcome DIAL Core read from the answer of an MCP call: success, tool_error (the tool answered a result with '
            || 'isError true) or error (a JSON-RPC error, see mcp_error_code); any other value Core reports is stored '
            || 'as reported. A failed tool call often answers 200, so count failures by mcp_outcome as well as by '
            || 'success. NULL for a row that is not an MCP call, for a non-2xx answer (see response_status), for an '
            || 'answer Core did not read (no JSON-RPC response, compressed, too large, or written while its log writer '
            || 'was behind), for an alias or router row, for a Core version without the field, and on rows ingested '
            || 'before the column existed until they are re-ingested.',
        'MCP outcome', 'response', FALSE, FALSE, 48),
       ('dial_usage_log', 'mcp_error_code', 'mcp_error_code', 'long', NULL, TRUE,
        'JSON-RPC error code of an MCP call whose mcp_outcome is error, for example -32602 (invalid params). NULL '
            || 'for any other outcome, when no outcome was reported, and on rows ingested before the column existed '
            || 'until they are re-ingested. The error message is never logged.',
        'MCP error code', 'response', FALSE, FALSE, 49)
ON CONFLICT (table_name, source_name) DO NOTHING;
