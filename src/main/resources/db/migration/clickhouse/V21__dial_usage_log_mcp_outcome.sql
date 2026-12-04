-- Outcome and JSON-RPC error code of an MCP call; see openspec/specs/data-sync/spec.md.
ALTER TABLE dial_usage_log
    ADD COLUMN IF NOT EXISTS mcp_outcome LowCardinality(Nullable(String)),
    ADD COLUMN IF NOT EXISTS mcp_error_code Nullable(Int64);
