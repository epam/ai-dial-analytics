-- Catalog row for dial_usage_log.budget_package (clickhouse/V24) and corrected budget_outcome description; see openspec/specs/table-management/spec.md.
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

UPDATE column_mapping
   SET description = 'Outcome of the budget check: paid (a budget paid), no_budget (no budget could be charged: none covers the '
                         || 'caller and the model, the one named or set as default does not apply, or none was named where '
                         || 'DIAL Core requires it) or exhausted (the budget that would pay, or a spending cap, was used up); '
                         || 'any other value the producer reports is stored as reported. no_budget and exhausted appear in '
                         || 'shadow mode, and in enforce mode when the producer writes a row for the request it refuses (DIAL '
                         || 'Core does by default); such a row has a refusal status and success false. A used-up cap that is '
                         || 'not attached to a budget is reported in enforce mode only. NULL when no check finished, and on '
                         || 'rows ingested before the column existed until they are re-ingested.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'budget_outcome'
   AND description = 'Outcome of the budget check: paid (a budget paid), no_budget (none covers the caller and the model) or '
                         || 'exhausted (every such budget was used up); any other value the producer reports is stored as '
                         || 'reported. no_budget and exhausted appear in shadow mode, and in enforce mode when the producer '
                         || 'writes a row for the request it refuses (DIAL Core does by default); such a row has a refusal '
                         || 'status and success false. NULL when no check finished, and on rows ingested before the column '
                         || 'existed until they are re-ingested.';
