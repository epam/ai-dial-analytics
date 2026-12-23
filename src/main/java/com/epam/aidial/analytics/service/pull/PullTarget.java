package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.service.table.ColumnMappingEntity;

import java.util.List;

/**
 * A {@code pull} pipeline's target as its declaration resolves against the catalog.
 *
 * @param table   the target's name
 * @param columns the mapped columns, in declaration order
 * @param key     the key columns, in {@code write.key} order; a subset of {@code columns}
 * @param history the version columns, or {@code null} in {@code latest} mode
 */
public record PullTarget(String table, List<Column> columns, List<Column> key, History history) {

    public static final String VALID_FROM = "valid_from";
    public static final String VALID_TO = "valid_to";
    public static final String VALID_FROM_SOURCE = "valid_from_source";

    /** A mapped column: its catalog row and the record member it is copied from. */
    public record Column(ColumnMappingEntity mapping, String source) {

        public String name() {
            return mapping.getName();
        }

        public String physical() {
            return mapping.getSourceName();
        }
    }

    /** The physical names of the columns ADAS fills in {@code history} mode. */
    public record History(String validFrom, String validTo, String validFromSource) {
    }
}
