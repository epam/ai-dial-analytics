-- Catalog row for the dial_usage_log root_deployment column added by clickhouse/V19; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'root_deployment', 'root_deployment', 'string', NULL, TRUE,
        'Deployment or route the client called in the request that started the chain: an alias, router, '
            || 'application, route or model. Every row of one request has the same value, the calls an '
            || 'interceptor makes included. Cost per root is the sum of deployment_price grouped by this column; '
            || 'summing total_price counts nested calls more than once. NULL when DIAL Core answered before it '
            || 'resolved the deployment or route, when the row or the request''s key comes from a Core version '
            || 'without the field, and on rows ingested before the column existed until they are re-ingested.',
        'Root deployment', 'deployment', FALSE, FALSE, 46)
ON CONFLICT (table_name, source_name) DO NOTHING;
