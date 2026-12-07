-- Re-describe dial_usage_log.mcp_method and mcp_tool_call_name where they hold the seeded text; see openspec/specs/table-management/spec.md.
UPDATE column_mapping
   SET description = 'JSON-RPC method of an MCP call, for example tools/call or tools/list; empty when unknown. Other '
                         || 'rows can hold a JSON-RPC method too, so select MCP calls with event_kind = ''mcp''. Rows '
                         || 'ingested before the method was read from the DIAL Core report are empty for calls whose '
                         || 'request body was not logged, until they are re-ingested.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'mcp_method'
   AND description = 'MCP method invoked, for MCP endpoint requests.';

UPDATE column_mapping
   SET description = 'Name of the tool in an MCP tools/call, cut at 256 characters; empty for other MCP methods and when '
                         || 'unknown. Rows ingested before the tool was read from the DIAL Core report can hold a name for '
                         || 'other methods too, such as the prompt of a prompts/get, and are empty for calls whose request '
                         || 'body was not logged, until they are re-ingested.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'mcp_tool_call_name'
   AND description = 'Name of the MCP tool call, for MCP endpoint requests.';
