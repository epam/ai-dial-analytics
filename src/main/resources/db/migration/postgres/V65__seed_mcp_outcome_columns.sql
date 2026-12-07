-- Catalog rows for the dial_usage_log mcp_outcome and mcp_error_code columns added by clickhouse/V21; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'mcp_outcome', 'mcp_outcome', 'string', NULL, TRUE,
        'Result of an MCP call as read from its JSON-RPC answer: success, tool_error (the tool reported a failure) or '
            || 'error (a JSON-RPC error, see mcp_error_code). A failed tool call often answers 200 with success true, so '
            || 'count failed tool calls with mcp_method = ''tools/call'' AND (NOT success OR mcp_outcome IN '
            || '(''tool_error'', ''error'')). NULL when the answer was not read, which includes rows that are not MCP '
            || 'calls and non-2xx answers (see response_status), and on rows ingested before the column existed until '
            || 'they are re-ingested.',
        'MCP outcome', 'response', FALSE, FALSE, 48),
       ('dial_usage_log', 'mcp_error_code', 'mcp_error_code', 'long', NULL, TRUE,
        'JSON-RPC error code of an MCP call whose mcp_outcome is error, for example -32602 (invalid params). NULL '
            || 'for any other outcome, when no outcome was reported, and on rows ingested before the column existed '
            || 'until they are re-ingested. The error message is never logged.',
        'MCP error code', 'response', FALSE, FALSE, 49)
ON CONFLICT (table_name, source_name) DO NOTHING;
