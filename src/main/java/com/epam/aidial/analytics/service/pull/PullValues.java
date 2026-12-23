package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.table.ClickHouseTypeMapper;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.WriteTimestampNormalizer;
import com.epam.aidial.analytics.service.table.WriteValuePreparer;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The canonical form in which a {@code pull} pipeline compares, digests and inserts a value: what the column stores,
 * spelled one way. A snapshot value and a stored one have the same canonical form exactly when the column cannot tell
 * them apart. Numbers are {@code Long} or a plain decimal string, times are the storage spelling, a map is sorted.
 */
@Component
@RequiredArgsConstructor
public class PullValues {

    private static final DateTimeFormatter STORED_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS");
    private static final int DECIMAL_SCALE = ClickHouseTypeMapper.DECIMAL_SCALE;

    private final WriteValuePreparer preparer;
    private final WriteTimestampNormalizer timestamps;
    private final JsonMapper jsonMapper;

    /**
     * The canonical form of a document value for {@code column}.
     *
     * @throws TableValidationException naming {@code place}, the column and its rule, never the value
     */
    public Object fromDocument(ColumnMappingEntity column, Object value, String place) {
        return canonical(column, preparer.prepareUnquoted(column, value, place));
    }

    /** The canonical form of a stored value, read as {@code toJSONString(column)}, which is null for a null. */
    public Object fromStored(ColumnMappingEntity column, String json) {
        return canonical(column, json == null ? null : storedReader().readValue(json));
    }

    /** The instant an ISO-8601 text with a zone names, cut to milliseconds, or empty when {@code value} is no such text. */
    public Optional<Instant> instant(Object value) {
        try {
            return value == null ? Optional.empty() : Optional.of(storedInstant((String) timestamps.normalize("", value, 0)));
        } catch (TableValidationException ex) {
            return Optional.empty();
        }
    }

    /** A canonical value as an API response shows it: ISO-8601 times and numbers as numbers. */
    public static Object display(ColumnMappingEntity column, Object canonical) {
        if (canonical instanceof List<?> elements) {
            return elements.stream().map(element -> displayScalar(column.getElementType(), element)).toList();
        }
        return displayScalar(column.getType(), canonical);
    }

    private static Object displayScalar(QueryFieldType type, Object canonical) {
        if (canonical == null) {
            return null;
        }
        return switch (type) {
            case TIMESTAMP -> storedInstant((String) canonical).toString();
            case DECIMAL -> new BigDecimal((String) canonical);
            default -> canonical;
        };
    }

    static String storedTime(Instant instant) {
        return STORED_TIME.format(instant.atOffset(ZoneOffset.UTC));
    }

    private static Instant storedInstant(String text) {
        return LocalDateTime.parse(text, STORED_TIME).toInstant(ZoneOffset.UTC);
    }

    private static Object canonical(ColumnMappingEntity column, Object value) {
        if (column.getType() == QueryFieldType.ARRAY) {
            // ClickHouse has no nullable array or map: a null is stored as an empty one.
            return value == null ? List.of()
                    : ((List<?>) value).stream().map(element -> scalar(column.getElementType(), element)).toList();
        }
        if (column.getType() == QueryFieldType.MAP) {
            return value == null ? Map.of() : new TreeMap<>((Map<?, ?>) value);
        }
        return value == null ? null : scalar(column.getType(), value);
    }

    private static Object scalar(QueryFieldType type, Object value) {
        return switch (type) {
            case INTEGER, LONG -> new BigDecimal(value.toString()).longValueExact();
            case DECIMAL -> decimal(new BigDecimal(value.toString()));
            case UUID -> value.toString().toLowerCase(Locale.ROOT);
            default -> value;
        };
    }

    /** The digits past the column's scale are cut, as ClickHouse cuts them. */
    private static String decimal(BigDecimal value) {
        // A value below the scale is zero; rescaling a tiny exponent would build a number with that many digits.
        if (value.signum() == 0 || (long) value.precision() - value.scale() < -DECIMAL_SCALE) {
            return "0";
        }
        final BigDecimal cut = value.scale() > DECIMAL_SCALE ? value.setScale(DECIMAL_SCALE, RoundingMode.DOWN) : value;
        return cut.signum() == 0 ? "0" : cut.stripTrailingZeros().toPlainString();
    }

    private ObjectReader storedReader() {
        return jsonMapper.readerFor(Object.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }
}
