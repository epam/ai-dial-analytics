package com.epam.aidial.analytics.exception;

/**
 * A pipeline path references a column the calling identity's effective read-column policy excludes — a column an
 * explicit list leaves out, or a {@code sensitive} column for a {@code non_sensitive} reader. Mapped to HTTP 403 with the
 * stable code {@code column_not_entitled}.
 */
public class ColumnNotEntitledException extends RuntimeException {
    public ColumnNotEntitledException(String message) {
        super(message);
    }
}
