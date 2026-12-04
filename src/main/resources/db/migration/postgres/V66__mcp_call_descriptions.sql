-- Re-describe dial_usage_log.mcp_method and mcp_tool_call_name where they hold the seeded text; see openspec/specs/table-management/spec.md.
UPDATE column_mapping
   SET description = 'JSON-RPC method of an MCP call, for example tools/call or tools/list, as DIAL Core reports it, or '
                         || 'read from the request body for a Core version that does not report it. Filled for secured '
                         || 'calls, which have no body, when Core reports it. Empty on a row that is not an MCP call.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'mcp_method'
   AND description = 'MCP method invoked, for MCP endpoint requests.';

UPDATE column_mapping
   SET description = 'Name of the tool of an MCP tools/call, as DIAL Core reports it (cut at 256 characters), or read '
                         || 'from the request body (params.name) for a Core version that does not report it. Filled for '
                         || 'secured calls, which have no body, when Core reports it. Empty for any other MCP method and '
                         || 'on a row that is not an MCP call.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'mcp_tool_call_name'
   AND description = 'Name of the MCP tool call, for MCP endpoint requests.';
