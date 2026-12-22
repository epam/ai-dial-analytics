-- Re-describe dial_usage_log.budget_outcome: what no_budget and exhausted cover; see openspec/specs/table-management/spec.md.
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
