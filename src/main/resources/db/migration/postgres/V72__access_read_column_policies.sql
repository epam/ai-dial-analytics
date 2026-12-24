-- Convert stored access entries to read-column policies and drop the retired sensitive key; openspec/specs/table-access-control/spec.md
DO $$
DECLARE
    t        RECORD;
    acc      JSONB;
    cp       JSONB;
    marks    JSONB;
    cleared  TEXT[];
    readers  TEXT[];
    hidden   TEXT[];
    changed  TEXT[];
    grantee  TEXT;
    kept     JSONB;
    gen      BIGINT;
BEGIN
    FOR t IN SELECT name, access, column_policies, access_generation, access_role_generations
               FROM table_definition ORDER BY name FOR UPDATE LOOP
        acc := COALESCE(t.access, '{}'::jsonb);
        cp := COALESCE(t.column_policies, '{}'::jsonb);
        changed := ARRAY[]::TEXT[];
        cleared := ARRAY(SELECT jsonb_array_elements_text(
                CASE WHEN jsonb_typeof(acc -> 'sensitive') = 'array' THEN acc -> 'sensitive' ELSE '[]'::jsonb END));
        readers := ARRAY(SELECT jsonb_array_elements_text(
                CASE WHEN jsonb_typeof(acc -> 'read') = 'array' THEN acc -> 'read' ELSE '[]'::jsonb END));
        hidden := ARRAY(
                SELECT c.name FROM column_mapping c WHERE c.table_name = t.name AND c.sensitive
                UNION
                SELECT e.name || '.' || c.name
                  FROM table_definition e JOIN column_mapping c ON c.table_name = e.name
                 WHERE e.source_table = t.name AND c.sensitive);

        FOREACH grantee IN ARRAY cleared LOOP
            IF COALESCE(jsonb_typeof(cp -> grantee), 'null') <> 'array' THEN
                cp := cp || jsonb_build_object(grantee, jsonb_build_object('selector', 'all'));
            END IF;
            changed := changed || grantee;
        END LOOP;

        FOREACH grantee IN ARRAY readers LOOP
            IF NOT grantee = ANY (cleared) AND COALESCE(jsonb_typeof(cp -> grantee), 'null') = 'null' THEN
                cp := cp || jsonb_build_object(grantee, jsonb_build_object('selector', 'non_sensitive'));
                changed := changed || grantee;
            END IF;
        END LOOP;

        FOR grantee IN SELECT k FROM jsonb_object_keys(cp) AS k LOOP
            IF NOT grantee = ANY (cleared) AND jsonb_typeof(cp -> grantee) = 'array' THEN
                kept := (SELECT COALESCE(jsonb_agg(n ORDER BY o), '[]'::jsonb)
                           FROM jsonb_array_elements_text(cp -> grantee) WITH ORDINALITY AS x(n, o)
                          WHERE NOT n = ANY (hidden));
                IF jsonb_array_length(kept) <> jsonb_array_length(cp -> grantee) THEN
                    IF jsonb_array_length(kept) = 0 THEN
                        RAISE EXCEPTION 'cannot convert the access entry of role ''%'' on table ''%'': every column its list names '
                                'is sensitive, so it has no conversion that keeps its meaning; give the role a list naming a '
                                'non-sensitive column, or remove the entry, and start again', grantee, t.name;
                    END IF;
                    cp := cp || jsonb_build_object(grantee, kept);
                    changed := changed || grantee;
                END IF;
            END IF;
        END LOOP;

        IF cardinality(changed) > 0 OR acc -> 'sensitive' IS NOT NULL THEN
            gen := CASE WHEN cardinality(changed) > 0 THEN t.access_generation + 1 ELSE t.access_generation END;
            marks := COALESCE(t.access_role_generations, '{}'::jsonb);
            FOREACH grantee IN ARRAY changed LOOP
                marks := marks || jsonb_build_object(grantee, gen);
                RAISE NOTICE 'access conversion: table %, role %, retired sensitive grant %: columns % -> %',
                    t.name, grantee, grantee = ANY (cleared), COALESCE(t.column_policies -> grantee, 'null'::jsonb), cp -> grantee;
            END LOOP;
            UPDATE table_definition
               SET access = acc - 'sensitive',
                   column_policies = cp,
                   access_generation = gen,
                   access_role_generations = marks
             WHERE name = t.name;
        END IF;
    END LOOP;
END $$;
