-- Catalog rows for the dial_usage_log cost_object_id and cost_object_source columns added by clickhouse/V22; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'cost_object_id', 'cost_object_id', 'string', NULL, TRUE,
        'Cost object of the caller that started the call chain, as DIAL Core reports it on every row of the request, '
            || 'model and non-model rows alike, whatever the spending-limits mode; cost_object_source says where it came '
            || 'from. Unlike budget_cost_object it is set for an API key caller with spending limits off too. Copied as '
            || 'reported, never derived from project_id or budget_cost_object. NULL on rows from a Core version without '
            || 'the field, on the row a background Responses job writes when the job started before such an upgrade, and '
            || 'on rows ingested before the column existed until they are re-ingested.',
        'Cost object', 'cost', FALSE, FALSE, 50),
       ('dial_usage_log', 'cost_object_source', 'cost_object_source', 'string', NULL, TRUE,
        'Where DIAL Core took cost_object_id from: claim (the token''s claim at the identity provider''s '
            || 'costObjectPath), key (the cost object of the API key''s budget binding, else the key''s project), header '
            || '(named by the root request''s X-DIAL-COST-OBJECT or X-DIAL-BUDGET header, where the identity provider '
            || 'sets no costObjectPath) or default (Core''s default cost object: the caller has no project of its own); '
            || 'any other value the producer reports is stored as reported. NULL when Core reports no source, which '
            || 'includes every row whose cost_object_id is NULL, and on rows ingested before the column existed until '
            || 'they are re-ingested.',
        'Cost object source', 'cost', FALSE, FALSE, 51)
ON CONFLICT (table_name, source_name) DO NOTHING;
