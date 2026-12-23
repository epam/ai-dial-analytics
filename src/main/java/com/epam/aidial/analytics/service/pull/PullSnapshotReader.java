package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.configuration.PullProperties;
import com.epam.aidial.analytics.exception.PayloadTooLargeException;
import com.epam.aidial.analytics.exception.SnapshotRejectedException;
import com.epam.aidial.analytics.exception.SnapshotRejectedException.Reason;
import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maps a source's response body to rows, or refuses it whole: the {@code expect} members, the {@code as_of} age, then
 * every record. No message carries a value of the document (capability {@code pull-pipeline}).
 */
@Component
@RequiredArgsConstructor
public class PullSnapshotReader {

    /** What {@link #member} answers for a member the document does not have, as opposed to one that is null. */
    private static final Object ABSENT = new Object();

    private final PullValues values;
    private final PullProperties properties;

    /**
     * Validates the whole document.
     *
     * @param spec the declaration, armed or complete enough to be
     */
    public PullSnapshot read(PullSpec spec, PullTarget target, Map<String, Object> document, Instant now) {
        requireExpected(spec.source().expect(), document);
        final Instant asOf = asOf(spec.source().asOf(), document, now);
        if (!(member(document, spec.source().records()) instanceof List<?> records)) {
            throw invalid("source.records '" + spec.source().records() + "' is not an array in the snapshot");
        }
        if (records.size() > properties.maxRecords()) {
            throw new PayloadTooLargeException("the snapshot has " + records.size() + " records, more than pull.max-records ("
                    + properties.maxRecords() + ")");
        }
        final Map<List<Object>, PullSnapshot.Entry> entries = LinkedHashMap.newLinkedHashMap(records.size());
        final Map<List<Object>, Integer> positions = HashMap.newHashMap(records.size());
        final int[] key = target.key().stream().mapToInt(target.columns()::indexOf).toArray();
        for (int i = 0; i < records.size(); i++) {
            final int position = i + 1;
            final PullSnapshot.Entry entry = entry(spec, target, records.get(i), position);
            final List<Object> entryKey = keyOf(entry.values(), key);
            final Integer first = positions.putIfAbsent(entryKey, position);
            if (first != null) {
                throw invalid("records " + first + " and " + position + " have the same key " + spec.write().key());
            }
            entries.put(entryKey, entry);
        }
        return new PullSnapshot(asOf, entries);
    }

    static List<Object> keyOf(List<Object> values, int[] key) {
        final List<Object> picked = new ArrayList<>(key.length);
        for (final int index : key) {
            picked.add(values.get(index));
        }
        return picked;
    }

    private PullSnapshot.Entry entry(PullSpec spec, PullTarget target, Object item, int position) {
        final String place = "record " + position;
        if (!(item instanceof Map<?, ?> fields)) {
            throw invalid(place + " is not an object");
        }
        final List<Object> row = new ArrayList<>(target.columns().size());
        for (final PullTarget.Column column : target.columns()) {
            final Object value = member(fields, column.source());
            if (value == ABSENT) {
                throw invalid(place + " has no member '" + column.source() + "', mapped to column '" + column.name() + "'");
            }
            try {
                row.add(values.fromDocument(column.mapping(), value, place));
            } catch (TableValidationException ex) {
                throw invalid(ex.getMessage() + " (member '" + column.source() + "')");
            }
        }
        final String changedAt = spec.write().changedAt();
        if (changedAt == null) {
            return new PullSnapshot.Entry(row, null);
        }
        final Object edited = member(fields, changedAt);
        if (edited == ABSENT) {
            throw invalid(place + " has no member '" + changedAt + "', declared as write.changed_at");
        }
        return new PullSnapshot.Entry(row, edited == null ? null : values.instant(edited).orElseThrow(() -> invalid(
                place + ": member '" + changedAt + "', declared as write.changed_at, is not an ISO-8601 timestamp with a zone")));
    }

    private static void requireExpected(Map<String, Object> expect, Map<String, Object> document) {
        if (expect == null) {
            return;
        }
        expect.forEach((path, expected) -> {
            if (!same(expected, member(document, path))) {
                throw new SnapshotRejectedException(Reason.FORMAT_UNSUPPORTED, "the snapshot's '" + path
                        + "' is not the value source.expect declares (" + expected + ")");
            }
        });
    }

    private static boolean same(Object expected, Object actual) {
        if (expected instanceof Number && actual instanceof Number) {
            return new BigDecimal(expected.toString()).compareTo(new BigDecimal(actual.toString())) == 0;
        }
        return expected.equals(actual);
    }

    private Instant asOf(PullSpec.AsOf declared, Map<String, Object> document, Instant now) {
        if (declared == null) {
            return null;
        }
        final Object value = member(document, declared.field());
        final Instant asOf = (value == ABSENT ? Optional.<Instant>empty() : values.instant(value))
                .orElseThrow(() -> invalid("the snapshot's '" + declared.field()
                        + "', declared as source.as_of, is absent, null or not an ISO-8601 timestamp with a zone"));
        final Duration maxAge = PullDuration.parse(declared.maxAge()).orElseThrow();
        final Duration age = Duration.between(asOf, now);
        if (age.abs().compareTo(maxAge) > 0) {
            throw new SnapshotRejectedException(Reason.STALE, "the snapshot was built " + age.abs().toSeconds() + " s "
                    + (age.isNegative() ? "in the future" : "ago") + ", more than source.as_of.max_age (" + declared.maxAge() + ")");
        }
        return asOf;
    }

    /** The member at a dotted path; {@code null} below an explicit null, {@link #ABSENT} when any step does not exist. */
    private static Object member(Map<?, ?> from, String path) {
        Object current = from;
        for (final String name : path.split("\\.")) {
            if (current == null) {
                return null;
            }
            if (!(current instanceof Map<?, ?> fields) || !fields.containsKey(name)) {
                return ABSENT;
            }
            current = fields.get(name);
        }
        return current;
    }

    private static SnapshotRejectedException invalid(String message) {
        return new SnapshotRejectedException(Reason.INVALID, message);
    }
}
