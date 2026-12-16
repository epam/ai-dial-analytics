-- Re-describe dial_usage_log.spending_limits_mode: API key callers are checked too; see openspec/specs/table-management/spec.md.
UPDATE column_mapping
   SET description = 'DIAL Core spending-limits mode when the request''s limits were checked: off, shadow or enforce; any '
                         || 'other value the producer reports is stored as reported. Set on the row of a model call whose '
                         || 'limits the producer checked: a token caller''s in every mode, and an API key caller''s while '
                         || 'the mode is shadow or enforce, so off appears on token callers'' rows only. NULL on other '
                         || 'rows, on a call whose limits the producer did not check (an API key caller while the mode is '
                         || 'off, or of a producer that checks token callers only), and on rows ingested before the '
                         || 'column existed until they are re-ingested.'
 WHERE table_name = 'dial_usage_log' AND source_name = 'spending_limits_mode'
   AND description = 'DIAL Core spending-limits mode when the request''s limits were checked: off, shadow or enforce; any '
                         || 'other value the producer reports is stored as reported. Set on the model call''s row of a token '
                         || 'caller only. NULL for an API key caller, on other rows, and on rows ingested before the column '
                         || 'existed until they are re-ingested.';
