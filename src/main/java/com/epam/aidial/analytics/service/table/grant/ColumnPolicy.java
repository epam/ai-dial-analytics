package com.epam.aidial.analytics.service.table.grant;

import com.fasterxml.jackson.annotation.JsonValue;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * A role's read-column policy on a table: a live selector, {@code all} or {@code non_sensitive}, or an explicit list of
 * exposed column names (see {@code openspec/specs/table-access-control/spec.md}, "Per-role column policies"). On the wire
 * and in the stored {@code column_policies} document a list is a JSON array and a selector is
 * {@code {"selector": "<name>"}}. A selector is kept as written, never expanded into names, so it is judged against the
 * columns and classification the catalog holds when a request is served.
 *
 * <p>Binding is strict: a {@code columns} that is neither an array nor an object, an object member other than
 * {@code selector}, a {@code selector} that is not a string, or a list item that is not a string fails to bind
 * ({@code 400}). Whether the selector names a known one and the list is non-empty is judged by the service
 * ({@code 422}).
 *
 * @param selector the selector name, or {@code null} for a list
 * @param names    the listed names, or {@code null} for a selector
 */
@JsonDeserialize(using = ColumnPolicy.Deserializer.class)
public record ColumnPolicy(String selector, List<String> names) {

    /** Every column of the table and of its enrichments. */
    public static final String ALL = "all";

    /** Every such column not classified {@code sensitive} when the request is served. */
    public static final String NON_SENSITIVE = "non_sensitive";

    /** The known selector names. */
    public static final Set<String> SELECTORS = Set.of(ALL, NON_SENSITIVE);

    public static final ColumnPolicy ALL_COLUMNS = new ColumnPolicy(ALL, null);

    public static final ColumnPolicy NON_SENSITIVE_COLUMNS = new ColumnPolicy(NON_SENSITIVE, null);

    /** A selector policy. */
    public static ColumnPolicy selector(String selector) {
        return new ColumnPolicy(selector, null);
    }

    /** A list policy, sorted and de-duplicated. */
    public static ColumnPolicy list(List<String> names) {
        return new ColumnPolicy(null, List.copyOf(new TreeSet<>(names)));
    }

    /** Whether this is a selector rather than a list. */
    public boolean isSelector() {
        return selector != null;
    }

    /** The listed names, or an empty list for a selector. */
    public List<String> listed() {
        return names == null ? List.of() : names;
    }

    /** Whether this policy admits the column named {@code name}, classified {@code sensitive} or not. */
    public boolean admits(String name, boolean sensitive) {
        if (!isSelector()) {
            return names.contains(name);
        }
        return ALL.equals(selector) || NON_SENSITIVE.equals(selector) && !sensitive;
    }

    /** The JSON form: an array for a list, {@code {"selector": ...}} for a selector. */
    @JsonValue
    public Object json() {
        return isSelector() ? Map.of("selector", selector) : names;
    }

    /** Binds an array of strings or a {@code {"selector": "<string>"}} object, and nothing else. */
    public static class Deserializer extends ValueDeserializer<ColumnPolicy> {

        @Override
        public ColumnPolicy deserialize(JsonParser p, DeserializationContext ctxt) {
            if (p.currentToken() == JsonToken.START_ARRAY) {
                final List<String> names = new ArrayList<>();
                for (JsonToken token = p.nextToken(); token != JsonToken.END_ARRAY; token = p.nextToken()) {
                    if (token != JsonToken.VALUE_STRING) {
                        throw ctxt.wrongTokenException(p, String.class, JsonToken.VALUE_STRING, "every listed column must be a string");
                    }
                    names.add(p.getString());
                }
                return new ColumnPolicy(null, names);
            }
            if (p.currentToken() != JsonToken.START_OBJECT) {
                throw ctxt.wrongTokenException(p, ColumnPolicy.class, JsonToken.START_ARRAY,
                        "'columns' is an array of column names or {\"selector\": \"all\" | \"non_sensitive\"}");
            }
            String selector = "";
            for (JsonToken token = p.nextToken(); token != JsonToken.END_OBJECT; token = p.nextToken()) {
                final String member = p.currentName();
                if (!"selector".equals(member)) {
                    throw ctxt.wrongTokenException(p, ColumnPolicy.class, JsonToken.END_OBJECT,
                            "a 'columns' object takes 'selector' only, not '" + member + "'");
                }
                if (p.nextToken() != JsonToken.VALUE_STRING) {
                    throw ctxt.wrongTokenException(p, String.class, JsonToken.VALUE_STRING, "'selector' must be a string");
                }
                selector = p.getString();
            }
            return new ColumnPolicy(selector, null);
        }
    }
}
