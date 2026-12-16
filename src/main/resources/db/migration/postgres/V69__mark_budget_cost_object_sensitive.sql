-- Mark dial_usage_log.budget_cost_object sensitive like cost_object_id; see openspec/specs/table-management/spec.md.
UPDATE column_mapping SET sensitive = TRUE
 WHERE table_name = 'dial_usage_log' AND source_name = 'budget_cost_object';
