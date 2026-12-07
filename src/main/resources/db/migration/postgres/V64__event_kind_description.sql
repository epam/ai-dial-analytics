-- Re-describe dial_usage_log.event_kind with the native-API, count_tokens and rate kinds; see openspec/specs/table-management/spec.md.
UPDATE column_mapping
   SET description = 'Kind of event, derived from the request URI: llm_call (chat completions, Anthropic Messages and '
                         || 'OpenAI Responses calls), embedding, mcp, route, count_tokens (an Anthropic token count, '
                         || 'which generates nothing) or rate (a rating), or empty when none match. Anthropic Messages, '
                         || 'OpenAI Responses, token-count and rating rows ingested before the classifier recognized '
                         || 'them read empty until they are re-ingested.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'event_kind'
   AND description = 'Kind of event, derived from the request URI: llm_call, embedding, mcp, route, or empty when none match.';
