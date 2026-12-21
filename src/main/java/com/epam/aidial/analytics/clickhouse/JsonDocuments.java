package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.data_formats.internal.BinaryStreamReader;
import com.clickhouse.client.api.metadata.TableSchema;
import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.data.ClickHouseColumn;
import com.clickhouse.data.ClickHouseDataType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Rebuilds a ClickHouse {@code JSON} cell into the document it stores. The client decodes such a cell as a flat map keyed
 * by each leaf's full dotted path ({@code {"ctx.tags": [...]}}), in no stable order, and decodes every object inside an
 * array of the cell the same way. ClickHouse itself stores those same paths and renders them nested. So a document is
 * rebuilt by splitting each path on {@code .}, one key-ordered map per level, recursing into arrays.
 *
 * <p>A key that begins with a URI scheme and {@code ://}, such as a namespaced claim {@code https://example.com/roles},
 * is the one exception: from it on, the rest of the path is one key. Its dots belong to the URL, the host's and any in
 * the URL's path alike, so splitting there would invent levels ({@code {"https://example": {"com/roles": ...}}}) that the
 * writer never sent. A member stored under such a key keeps its full dotted path as its key.
 *
 * <p>Only a column the result schema types {@code JSON}, or an array of {@code JSON} at any depth, holds documents. A
 * {@code Map} column also decodes to a {@link Map}, but its keys are data that may contain dots ({@code http.method}), so
 * a rule keyed on the value's Java type would nest them. Inside a document every map is a path map: ClickHouse never
 * infers a {@code Map} type for a JSON value, and the catalog declares an {@code object} column as plain {@code JSON},
 * with no typed path that could hold one.
 *
 * <p>See {@code openspec/specs/structured-query/spec.md}, "Response envelope".
 */
public final class JsonDocuments {

    private static final Comparator<Map.Entry<?, ?>> BY_PATH = Comparator.comparing(entry -> String.valueOf(entry.getKey()));

    private JsonDocuments() {
    }

    /**
     * Whether {@code column} holds documents: a {@code JSON} column, which a {@code Nullable(JSON)} reports too, or an array
     * of them at any depth, such as {@code group_uniq_array} over an {@code object} field gives. {@link #document} rebuilds
     * an array's elements, so both take the same rebuild.
     */
    public static boolean isDocument(ClickHouseColumn column) {
        final ClickHouseColumn element = column.getDataType() == ClickHouseDataType.Array ? column.getArrayBaseColumn() : column;
        return element != null && element.getDataType() == ClickHouseDataType.JSON;
    }

    /**
     * {@code record}'s values with every {@link #isDocument document} column's cell rebuilt. A record without a schema, or
     * with no such column, comes back as its own map, so a read with no document costs nothing.
     */
    public static Map<String, Object> values(GenericRecord record) {
        final Map<String, Object> values = record.getValues();
        final TableSchema schema = record.getSchema();
        if (schema == null) {
            return values;
        }
        Map<String, Object> rebuilt = null;
        for (final ClickHouseColumn column : schema.getColumns()) {
            final String name = column.getColumnName();
            if (isDocument(column) && values.containsKey(name)) {
                if (rebuilt == null) {
                    rebuilt = new LinkedHashMap<>(values);
                }
                rebuilt.put(name, document(values.get(name)));
            }
        }
        return rebuilt == null ? values : rebuilt;
    }

    /**
     * One {@code JSON} cell, or a value inside one, as the document it stores. A path map nests; an array (a list or the
     * client's {@link BinaryStreamReader.ArrayValue}) becomes a list of its rebuilt elements; a scalar or null is itself.
     */
    public static Object document(Object cell) {
        return switch (cell) {
            case null -> null;
            case Map<?, ?> paths -> nest(paths);
            case BinaryStreamReader.ArrayValue array -> elements(array.asList());
            case List<?> list -> elements(list);
            default -> cell;
        };
    }

    /**
     * Places each path in turn, sorted. A path always sorts before every path that extends it, so the one collision
     * possible is a longer path meeting a value a shorter path already put at one of its prefixes; see {@link #place}.
     */
    private static Map<String, Object> nest(Map<?, ?> paths) {
        final Map<String, Object> root = new TreeMap<>();
        final List<Map.Entry<?, ?>> entries = new ArrayList<>(paths.entrySet());
        entries.sort(BY_PATH);
        for (final Map.Entry<?, ?> entry : entries) {
            place(root, String.valueOf(entry.getKey()), document(entry.getValue()));
        }
        return root;
    }

    /**
     * Walks {@code path}'s {@link #segments} from {@code root}, creating each missing level, and puts {@code value} at the
     * last. Where a segment already holds a value rather than a level, the rest of the path goes under one literal key
     * there ({@code {"a": 1, "a.b": 2}}), so no member is lost and no structure is invented.
     */
    private static void place(Map<String, Object> root, String path, Object value) {
        final List<String> segments = segments(path);
        final int last = segments.size() - 1;
        Map<String, Object> level = root;
        for (int i = 0; i < last; i++) {
            final Object next = level.get(segments.get(i));
            if (next == null) {
                final Level created = new Level();
                level.put(segments.get(i), created);
                level = created;
            } else if (next instanceof Level existing) {
                level = existing;
            } else {
                level.put(String.join(".", segments.subList(i, segments.size())), value);
                return;
            }
        }
        level.put(segments.get(last), value);
    }

    /**
     * {@code path} split at every {@code .}, empty segments kept, so {@code a..b} rebuilds the empty-keyed level it came
     * from. A segment that begins with a URI scheme and {@code ://} takes the rest of the path whole, so a URL key is
     * always a leaf and never a level. Joining the segments with {@code .} gives {@code path} back.
     */
    private static List<String> segments(String path) {
        final List<String> segments = new ArrayList<>();
        int start = 0;
        while (true) {
            final int dot = path.indexOf('.', start);
            if (dot < 0 || startsUrl(path, start)) {
                segments.add(path.substring(start));
                return segments;
            }
            segments.add(path.substring(start, dot));
            start = dot + 1;
        }
    }

    /**
     * Whether {@code path} at {@code from} begins with a URI scheme and {@code ://}: a letter, then letters, digits,
     * {@code +} or {@code -}. A dot, which RFC 3986 also allows in a scheme, is left out, so {@code a.b://c} stays a
     * member {@code a} holding the URL key {@code b://c} rather than one key.
     */
    private static boolean startsUrl(String path, int from) {
        if (from >= path.length() || !isAsciiLetter(path.charAt(from))) {
            return false;
        }
        int i = from + 1;
        while (i < path.length() && isSchemeChar(path.charAt(i))) {
            i++;
        }
        return path.startsWith("://", i);
    }

    private static boolean isSchemeChar(char c) {
        return isAsciiLetter(c) || c >= '0' && c <= '9' || c == '+' || c == '-';
    }

    private static boolean isAsciiLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    /**
     * A level {@link #place} made below a document's root, which a longer path may walk into. A value never is one: a map
     * among the values is the root of a document {@link #nest} rebuilt, a plain {@link TreeMap}, so a path that meets it
     * keeps the rest of its path whole like a path that meets any other value.
     */
    private static final class Level extends TreeMap<String, Object> {
    }

    private static List<Object> elements(List<?> items) {
        final List<Object> rebuilt = new ArrayList<>(items.size());
        for (final Object item : items) {
            rebuilt.add(document(item));
        }
        return rebuilt;
    }
}
