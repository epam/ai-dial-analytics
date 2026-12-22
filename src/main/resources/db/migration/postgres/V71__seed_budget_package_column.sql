-- Catalog row for the dial_usage_log budget_package column added by clickhouse/V24; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'budget_package', 'budget_package', 'string', NULL, TRUE,
        'Package (a named set of deployments in DIAL Core) through which the budget that decided covers the call: with '
            || 'budget_outcome paid, the package of the budget that paid; with exhausted, the package of the budget or '
            || 'spending cap behind that outcome. When several of its packages hold the deployment, the first by name. '
            || 'Copied as reported. NULL when that budget or cap covers every deployment, lists the deployment by name or '
            || 'has no package holding it, when budget_outcome is neither paid nor exhausted, on rows from a Core version '
            || 'without the field, and on rows ingested before the column existed until they are re-ingested.',
        'Budget package', 'cost', FALSE, FALSE, 57)
ON CONFLICT (table_name, source_name) DO NOTHING;
