package com.epam.aidial.analytics.clickhouse;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * How a list of values is split across statements when it is bound as one server-side query parameter. The client
 * sends query parameters in the request URI, which the server bounds ({@code http_max_uri_size}) and so may any proxy
 * in front of it, so a list is bound at most {@value #SIZE} values per statement: about 40 URI bytes per UUID in a
 * comma-separated string, about 46 in an {@link #arrayLiteral array literal}, so a statement stays well inside common
 * URI limits. Sized for UUIDs: a list of values of any length, such as the ingest ledger's blob keys, needs a cap on
 * characters too and is split where it is bound.
 */
public final class QueryParameterChunks {

    /** Values bound per statement. */
    public static final int SIZE = 1000;

    private QueryParameterChunks() {
    }

    /**
     * The text form of an {@code Array(String)} or {@code Array(UUID)} query parameter. The client hands a parameter to
     * the server as text, and a {@link java.util.List}'s own {@code toString} is not ClickHouse's array syntax; each
     * element is quoted with its backslashes and quotes escaped, so a value is never read as syntax.
     */
    public static String arrayLiteral(Collection<String> values) {
        final StringBuilder text = new StringBuilder("[");
        for (final String value : values) {
            if (text.length() > 1) {
                text.append(',');
            }
            text.append('\'').append(value.replace("\\", "\\\\").replace("'", "\\'")).append('\'');
        }
        return text.append(']').toString();
    }

    /** {@code values} in consecutive chunks of at most {@link #SIZE}, in order; views of {@code values}, not copies. */
    public static <T> List<List<T>> of(List<T> values) {
        final List<List<T>> chunks = new ArrayList<>();
        for (int start = 0; start < values.size(); start += SIZE) {
            chunks.add(values.subList(start, Math.min(values.size(), start + SIZE)));
        }
        return chunks;
    }
}
