package com.epam.aidial.analytics.service.setting;

import java.util.Optional;
import java.util.regex.Pattern;

/** The grammar of a connection name, shared by the {@code pull-sources} setting and a declaration's {@code source}. */
public final class PullConnectionName {

    private static final Pattern GRAMMAR = Pattern.compile("[a-z][a-z0-9_-]{0,63}");

    private PullConnectionName() {
    }

    public static Optional<String> problem(String connection) {
        if (connection == null || connection.isBlank()) {
            return Optional.of("is required");
        }
        return GRAMMAR.matcher(connection).matches() ? Optional.empty()
                : Optional.of("must start with a lowercase letter and hold only lowercase letters, digits, '_' and '-',"
                        + " at most 64 characters");
    }
}
