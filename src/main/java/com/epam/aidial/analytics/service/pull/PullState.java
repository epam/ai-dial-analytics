package com.epam.aidial.analytics.service.pull;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What the target holds, as far as a comparison needs it.
 *
 * @param rows    the number of current rows: the open ones in {@code history} mode, all in {@code latest}
 * @param current current rows by key, each list by {@code valid_from}; more than one row of a key is an interrupted write
 * @param closed  the last version of each snapshot key that has only closed rows ({@code history} only)
 */
public record PullState(long rows, Map<List<Object>, List<Row>> current, Map<List<Object>, Closed> closed) {

    /**
     * A current row.
     *
     * @param values          canonical values, in the order of {@link PullTarget#columns()}
     * @param validFrom       the version's start; {@code null} in {@code latest} mode
     * @param validFromSource where the start came from; {@code null} in {@code latest} mode
     * @param writtenAt       when ADAS wrote the row
     */
    public record Row(List<Object> values, Instant validFrom, String validFromSource, Instant writtenAt) {
    }

    /** A key's last closed version. */
    public record Closed(Instant validFrom, Instant validTo, Instant writtenAt) {
    }
}
