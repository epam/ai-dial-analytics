-- Catalog row for the dial_usage_log response_upstream_id column added by clickhouse/V20; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'response_upstream_id', 'response_upstream_id', 'string', NULL, TRUE,
        'Id of the model upstream DIAL Core chose for the request, the id set on the upstream in the model''s '
            || 'upstreams; response_upstream_uri is its endpoint. Tells apart upstreams that have no endpoint or '
            || 'share one. NULL for an upstream with no id, for a deployment without upstreams, for a feature call '
            || '(rate, tokenize, truncate_prompt, configuration) and a router''s own row, for a Core version without '
            || 'the field, and on rows ingested before the column existed until they are re-ingested. For a request '
            || 'Core sent to a translator it is the upstream chosen for that request, not the one that answered; the '
            || 'translator''s call back is a child row (core_parent_span_id) naming the upstream that did, so leave '
            || 'the parent out when counting requests per upstream.',
        'Response upstream id', 'response', FALSE, FALSE, 47)
ON CONFLICT (table_name, source_name) DO NOTHING;
