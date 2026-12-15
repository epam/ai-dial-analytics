-- Catalog rows for the dial_usage_log columns added by clickhouse/V23; see openspec/specs/table-management/spec.md.
INSERT INTO column_mapping (table_name, source_name, name, type, element_type, nullable, description,
                            display_name, tag, sensitive, heavy, ordinal)
VALUES ('dial_usage_log', 'api_key_id', 'api_key_id', 'string', NULL, TRUE,
        'Id of the API key that started the call chain (keys/platform/<name>), as DIAL Core reports it on every row of '
            || 'such a chain, the calls below the root, the router''s row and a background job''s row included, whatever '
            || 'the spending-limits mode. Sensitive: an administrator names the key, and the name can name a person. NULL '
            || 'for a caller with a token, for a key from a DIAL Core config file that declares no id, on rows from a Core '
            || 'version without the field, and on rows ingested before the column existed until they are re-ingested. '
            || 'A key deleted and created again under the same name keeps its api_key_id; api_key_uid tells the two apart.',
        'API key', 'principal', TRUE, FALSE, 52),
       ('dial_usage_log', 'api_key_uid', 'api_key_uid', 'string', NULL, TRUE,
        'Uid of the API key that started the call chain, as DIAL Core reports it beside api_key_id: set only for a key '
            || 'managed through Core''s API. An update of the key keeps it; a key deleted and created again under the same '
            || 'name keeps its api_key_id but gets a new uid, so group by this column to tell the two apart. Sensitive: '
            || 'Core derives it from the key''s name and creation time, so it can be linked back to the key. NULL for a '
            || 'key from a Core config file, whenever api_key_id is NULL, on rows from a Core version without the field, '
            || 'and on rows ingested before the column existed until they are re-ingested.',
        'API key uid', 'principal', TRUE, FALSE, 53),
       ('dial_usage_log', 'selection_router', 'selection_router', 'string', NULL, TRUE,
        'Router that decided the request, set only on the row of the deployment that served it; selection_attempt '
            || 'says which pick that was. NULL on the router''s own row, on the rows of calls below the serving one, '
            || 'under a router in proxy mode, on every row of a request no router decided, on rows from a Core version '
            || 'without the field, and on rows ingested before the column existed until they are re-ingested.',
        'Router', 'deployment', FALSE, FALSE, 54),
       ('dial_usage_log', 'selection_attempt', 'selection_attempt', 'long', NULL, TRUE,
        'Number of candidates the router tried, up to and including the one that served the request: 1 is the '
            || 'router''s first pick, a higher number means a fallback served it after the earlier candidates were '
            || 'skipped or failed. Set and NULL exactly where selection_router is.',
        'Router attempt', 'deployment', FALSE, FALSE, 55),
       ('dial_usage_log', 'cache_creation_tokens_by_ttl', 'cache_creation_tokens_by_ttl', 'object', NULL, FALSE,
        'Cache-write tokens of a model call split by cache TTL, as DIAL Core split and priced them, for example '
            || '{"1h": 300, "5m": 200}. Read one TTL with json_extract_long(cache_creation_tokens_by_ttl, ''1h''), which '
            || 'gives 0 for a TTL with no writes. The counts sum to at most cache_creation_tokens; the rest was priced '
            || 'without a TTL. A TTL the upstream adds later appears without a schema change. {} when no split was '
            || 'reported, which includes rows from a Core version without the field and rows ingested before the '
            || 'column existed until they are re-ingested.',
        'Cache creation tokens by TTL', 'token-usage', FALSE, FALSE, 56)
ON CONFLICT (table_name, source_name) DO NOTHING;
