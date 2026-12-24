package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.exception.PayloadTooLargeException;
import com.epam.aidial.analytics.exception.SnapshotRejectedException;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.epam.aidial.analytics.service.pull.PullTestData.VALUES;
import static com.epam.aidial.analytics.service.pull.PullTestData.column;
import static com.epam.aidial.analytics.service.pull.PullTestData.document;
import static com.epam.aidial.analytics.service.pull.PullTestData.reader;
import static com.epam.aidial.analytics.service.pull.PullTestData.spec;
import static com.epam.aidial.analytics.service.pull.PullTestData.target;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** "Snapshot format and age", "Record validation" and "Snapshot values stay out of errors and logs". */
class PullSnapshotReaderTest {

    private static final Instant NOW = Instant.parse("2026-12-23T10:00:00Z");
    private static final String GOOD = "{\"id\":\"a\",\"limits\":{\"month\":200},\"updatedAt\":null}";

    private static PullSnapshot read(String head, String records) {
        return reader(3).read(spec(true, true, null, null), target(true), document("{" + head + ",\"budgets\":" + records + "}"), NOW);
    }

    private static PullSnapshot records(String records) {
        return read("\"formatVersion\":1,\"builtAt\":\"2026-12-23T09:59:00Z\",\"other\":[1]", records);
    }

    private static PullSnapshot.Entry single(String recordJson) {
        return records("[" + recordJson + "]").records().values().iterator().next();
    }

    @Test
    void mapsMembersAndIgnoresTheRest() {
        final PullSnapshot snapshot = records("[{\"id\":\"a\",\"limits\":{\"month\":1234567890123456.123456,\"day\":1},"
                + "\"updatedAt\":\"2026-12-01T02:00:00.1239+02:00\",\"note\":{}}]");
        assertThat(snapshot.asOf()).isEqualTo("2026-12-23T09:59:00Z");
        final PullSnapshot.Entry entry = snapshot.records().get(List.<Object>of("a"));
        assertThat(entry.values()).containsExactly("a", "1234567890123456.123456", "2026-12-01 00:00:00.123");
        assertThat(entry.changedAt()).isEqualTo("2026-12-01T00:00:00.123Z");
    }

    @Test
    void nullIsAcceptedWhereAbsentIsNot() {
        assertThat(single("{\"id\":\"a\",\"limits\":{\"month\":null},\"updatedAt\":null}").values().get(1)).isNull();
        assertThat(single("{\"id\":\"a\",\"limits\":null,\"updatedAt\":null}").values().get(1)).isNull();
        assertThatThrownBy(() -> records("[" + GOOD + ",{\"id\":\"b\",\"limits\":{\"month\":1},\"updatedAt\":null},"
                + "{\"id\":\"c\",\"limits\":{},\"updatedAt\":null}]"))
                .hasMessageContaining("record 3").hasMessageContaining("limits.month");
        assertThatThrownBy(() -> records("[{\"id\":\"a\",\"limits\":{\"month\":1}}]")).hasMessageContaining("updatedAt");
        assertThatThrownBy(() -> records("[{\"id\":null,\"limits\":{\"month\":1},\"updatedAt\":null}]"))
                .hasMessageContaining("not nullable");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"formatVersion\":2,\"builtAt\":\"2026-12-23T10:00:00Z\" | snapshot_format_unsupported | formatVersion",
            "\"builtAt\":\"2026-12-23T10:00:00Z\"                     | snapshot_format_unsupported | formatVersion",
            "\"formatVersion\":1,\"builtAt\":\"2026-12-23T09:50:00Z\" | snapshot_stale              | max_age",
            "\"formatVersion\":1,\"builtAt\":\"2026-12-23T10:03:01Z\" | snapshot_stale              | future",
            "\"formatVersion\":1                                      | snapshot_invalid            | builtAt",
            "\"formatVersion\":1,\"builtAt\":null                     | snapshot_invalid            | builtAt",
            "\"formatVersion\":1,\"builtAt\":\"yesterday\"            | snapshot_invalid            | builtAt"})
    void refusesAnotherFormatOrAge(String head, String code, String named) {
        assertThatThrownBy(() -> read(head, "[]")).isInstanceOfSatisfying(SnapshotRejectedException.class,
                ex -> assertThat(ex.getReason().code()).isEqualTo(code)).hasMessageContaining(named);
    }

    @Test
    void ageExactlyAtTheLimitPassesBothWays() {
        assertThat(read("\"formatVersion\":1.0,\"builtAt\":\"2026-12-23T09:57:00Z\"", "[]").records()).isEmpty();
        assertThat(read("\"formatVersion\":1,\"builtAt\":\"2026-12-23T10:03:00Z\"", "[]").records()).isEmpty();
    }

    @Test
    void refusesWhatIsNotListOfDistinctRecords() {
        assertThatThrownBy(() -> records("{}")).hasMessageContaining("not an array");
        assertThatThrownBy(() -> records("[7]")).hasMessageContaining("record 1 is not an object");
        assertThatThrownBy(() -> records("[" + GOOD + "," + GOOD + "]")).hasMessageContaining("records 1 and 2");
        assertThatThrownBy(() -> records("[{},{},{},{}]")).isInstanceOf(PayloadTooLargeException.class);
    }

    @ParameterizedTest
    @EnumSource(value = QueryFieldType.class, names = "OBJECT", mode = EnumSource.Mode.EXCLUDE)
    void rejectedValueIsNeverQuoted(QueryFieldType type) {
        final String marker = "secret-policy-name";
        final ColumnMappingEntity column = column("checked", type, true);
        column.setElementType(QueryFieldType.INTEGER);
        column.setEnumValues(List.of("low"));
        final Object value = switch (type) {
            case STRING -> List.of(marker);
            case ARRAY -> Arrays.asList(1, marker);
            case MAP -> Map.of(marker, List.of(marker));
            default -> marker;
        };
        assertThatThrownBy(() -> VALUES.fromDocument(column, value, "record 1")).hasNoCause()
                .hasMessageContaining("record 1").hasMessageContaining("checked").hasMessageNotContaining(marker);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "STRING | \"a\\ud800\"", "STRING | \"\\udc00a\"", "STRING | \"\\ud800\\ud800\"", "ARRAY | [\"\\ud800\"]",
            "MAP | {\"k\":\"\\ud800\"}"})
    void textThatIsNoValidUnicodeIsRefused(QueryFieldType type, String sent) {
        final ColumnMappingEntity column = column("c", type, true);
        column.setElementType(type == QueryFieldType.ARRAY ? QueryFieldType.STRING : null);
        final Object value = document("{\"v\":" + sent + "}").get("v");
        assertThatThrownBy(() -> VALUES.fromDocument(column, value, "record 1"))
                .hasMessageContaining("record 1").hasMessageContaining("valid Unicode");
    }

    @Test
    void mapKeyThatIsNoValidUnicodeIsRefused() {
        final Map<String, Object> value = Map.of(String.valueOf(Character.MIN_LOW_SURROGATE), "v");
        assertThatThrownBy(() -> VALUES.fromDocument(column("c", QueryFieldType.MAP, true), value, "record 1"))
                .hasMessageContaining("record 1").hasMessageContaining("valid Unicode");
    }

    @Test
    void wholeSurrogatePairIsText() {
        assertThat(VALUES.fromDocument(column("c", QueryFieldType.STRING, true), document("{\"v\":\"\\ud83d\\ude00\"}").get("v"), "record 1"))
                .isEqualTo(Character.toString(0x1F600));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "DECIMAL | 200.00 | 200", "DECIMAL | 2E+2 | 200", "DECIMAL | \"200\" | 200", "DECIMAL | -0.0 | 0",
            "DECIMAL | 0.1234567890129 | 0.123456789012", "DECIMAL | 1e-999999999 | 0", "DECIMAL | -1e-13 | 0",
            "LONG | \"+42\" | 42", "INTEGER | 42 | 42", "BOOLEAN | true | true", "DATE | \"2026-12-01\" | \"2026-12-01\"",
            "TIMESTAMP | \"2026-12-01T00:00:00.123999Z\" | \"2026-12-01 00:00:00.123\"",
            "UUID | \"00000000-0000-4000-8000-00000000000A\" | \"00000000-0000-4000-8000-00000000000a\""})
    void valueEqualsWhatTheColumnStores(QueryFieldType type, String sent, String stored) {
        final ColumnMappingEntity column = column("c", type, true);
        final Object seen = VALUES.fromDocument(column, document("{\"v\":" + sent + "}").get("v"), "record 1");
        // Stored timestamps come back in the storage spelling, which the reader takes as is.
        assertThat(seen).isEqualTo(VALUES.fromStored(column, stored));
    }

    @Test
    void arraysAndMapsAreCanonical() {
        final ColumnMappingEntity array = column("a", QueryFieldType.ARRAY, true);
        array.setElementType(QueryFieldType.DECIMAL);
        assertThat(VALUES.fromDocument(array, document("{\"v\":[1.50,\"2\"]}").get("v"), "record 1"))
                .isEqualTo(VALUES.fromStored(array, "[1.5,2]"));
        assertThat(VALUES.fromDocument(array, null, "record 1")).isEqualTo(VALUES.fromStored(array, "[]"));
        final ColumnMappingEntity map = column("m", QueryFieldType.MAP, true);
        assertThat(VALUES.fromDocument(map, document("{\"v\":{\"b\":\"1\",\"a\":\"2\"}}").get("v"), "record 1"))
                .isEqualTo(VALUES.fromStored(map, "{\"a\":\"2\",\"b\":\"1\"}"));
    }
}
