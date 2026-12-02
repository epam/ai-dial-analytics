-- Clear nullable on object, array and map columns, which ClickHouse always materializes non-nullable; see openspec/specs/table-management/spec.md.
UPDATE column_mapping
   SET nullable = FALSE
 WHERE nullable
   AND type IN ('object', 'array', 'map');
