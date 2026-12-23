package com.epam.aidial.analytics.service.pull;

import com.epam.aidial.analytics.exception.PipelineValidationException;
import com.epam.aidial.analytics.service.enrichment.support.AppRoutePath;
import com.epam.aidial.analytics.service.pipeline.model.PullSpec;
import com.epam.aidial.analytics.service.setting.PullConnectionName;
import com.epam.aidial.analytics.service.setting.PullSourcesSettingService;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.ColumnMappingRepository;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import com.epam.aidial.analytics.service.table.TableStatus;
import com.epam.aidial.analytics.service.table.TableType;
import com.epam.aidial.analytics.service.table.TableWriteMode;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The rules of a {@code pull} declaration. {@link #requireWellFormed} holds on every write, a draft included;
 * {@link #validate} is the arming gate, which every snapshot runs again because the target may have changed since.
 */
@Component
@RequiredArgsConstructor
public class PullSpecValidator {

    private static final Pattern MEMBER_PATH = Pattern.compile("[^.\\s]+(?:\\.[^.\\s]+)*");
    private static final int MAX_MEMBER_PATH = 256;
    private static final Set<String> SOURCES_OF_VALID_FROM = Set.of("source", "observed");

    private final TableDefinitionRepository definitions;
    private final ColumnMappingRepository columnMappings;
    private final PullSourcesSettingService pullSources;

    /** Refuses a member that no later edit of another member could make valid. */
    public static void requireWellFormed(PullSpec spec) {
        final PullSpec.Source source = spec.source();
        if (source != null) {
            if (source.connection() != null) {
                PullConnectionName.problem(source.connection()).ifPresent(problem -> {
                    throw refuse("source.connection " + problem);
                });
            }
            if (source.path() != null) {
                AppRoutePath.problem(source.path()).ifPresent(problem -> {
                    throw refuse("source.path " + problem);
                });
            }
            requireMemberPath("source.records", source.records());
            requireDuration("source.confirm_after", source.confirmAfter());
            if (source.asOf() != null) {
                requirePresent("source.as_of.field", source.asOf().field());
                requireMemberPath("source.as_of.field", source.asOf().field());
                requirePresent("source.as_of.max_age", source.asOf().maxAge());
                requireDuration("source.as_of.max_age", source.asOf().maxAge());
            }
            if (source.expect() != null) {
                source.expect().forEach((member, value) -> {
                    requireMemberPath("source.expect", member);
                    if (value == null || value instanceof Map<?, ?> || value instanceof List<?>) {
                        throw refuse("source.expect." + member + " must be a string, a number or a boolean");
                    }
                });
            }
        }
        requireWellFormedColumns(spec.columns());
        requireWellFormedWrite(spec.write());
        final Integer percent = spec.guards() == null ? null : spec.guards().maxClosedPercent();
        if (percent != null && (percent < 0 || percent > 100)) {
            throw refuse("guards.max_closed_percent must be between 0 and 100");
        }
    }

    private static void requireWellFormedColumns(List<PullSpec.Column> columns) {
        if (columns == null) {
            return;
        }
        final Set<String> seen = new HashSet<>();
        for (int i = 0; i < columns.size(); i++) {
            final PullSpec.Column column = columns.get(i);
            if (column == null) {
                throw refuse("columns[" + i + "] is required");
            }
            requirePresent("columns[" + i + "].column", column.column());
            requirePresent("columns[" + i + "].source", column.source());
            requireMemberPath("columns[" + i + "].source", column.source());
            if (!seen.add(column.column())) {
                throw refuse("columns maps the column '" + column.column() + "' more than once");
            }
        }
    }

    private static void requireWellFormedWrite(PullSpec.Write write) {
        if (write == null) {
            return;
        }
        if (write.mode() != null && !PullSpec.MODE_HISTORY.equals(write.mode()) && !PullSpec.MODE_LATEST.equals(write.mode())) {
            throw refuse("write.mode '" + write.mode() + "' is not supported (allowed: history, latest)");
        }
        if (write.key() != null && (write.key().stream().anyMatch(StringUtils::isBlank)
                || new HashSet<>(write.key()).size() != write.key().size())) {
            throw refuse("write.key must list each key column once");
        }
        requireMemberPath("write.changed_at", write.changedAt());
        if (write.changedAt() != null && PullSpec.MODE_LATEST.equals(write.mode())) {
            throw refuse("write.changed_at is only valid with write.mode 'history'");
        }
    }

    /** The members an armed declaration needs and this one lacks, by their wire names. */
    public static List<String> missingMembers(PullSpec spec, String cron) {
        final List<String> missing = new ArrayList<>();
        final PullSpec.Source source = spec.source();
        if (source == null || StringUtils.isBlank(source.connection())) {
            missing.add("source.connection");
        }
        if (source == null || StringUtils.isBlank(source.path())) {
            missing.add("source.path");
        }
        if (source == null || StringUtils.isBlank(source.records())) {
            missing.add("source.records");
        }
        if (spec.columns() == null || spec.columns().isEmpty()) {
            missing.add("columns");
        }
        if (spec.write() == null || StringUtils.isBlank(spec.write().mode())) {
            missing.add("write.mode");
        }
        if (spec.write() == null || spec.write().key() == null || spec.write().key().isEmpty()) {
            missing.add("write.key");
        }
        if (StringUtils.isBlank(cron)) {
            missing.add("trigger.cron");
        }
        return missing;
    }

    /**
     * The arming gate. It takes the {@code pull-sources} lock last and holds it to the end of the caller's
     * transaction, so the source cannot be dropped from the allowlist before the pipeline is stored as enabled.
     */
    public void validateForArming(String target, PullSpec spec, String cron) {
        resolve(target, spec, cron);
        requireAllowed(spec, pullSources.allowsLocked(spec.source().connection(), spec.source().path()));
    }

    /** The same rules without the lock, for a run and a dry run. */
    public PullTarget validate(String target, PullSpec spec, String cron) {
        final PullTarget resolved = resolve(target, spec, cron);
        requireAllowed(spec, pullSources.allows(spec.source().connection(), spec.source().path()));
        return resolved;
    }

    private static void requireAllowed(PullSpec spec, boolean allowed) {
        if (!allowed) {
            throw refuse("the source (" + spec.source().connection() + ", " + spec.source().path()
                    + ") is not listed in the 'pull-sources' instance setting; an administrator allows it with"
                    + " PUT /v1/settings/pull-sources before the pipeline can run");
        }
    }

    private PullTarget resolve(String target, PullSpec spec, String cron) {
        requireWellFormed(spec);
        final List<String> missing = missingMembers(spec, cron);
        if (!missing.isEmpty()) {
            throw refuse("the declaration is incomplete, missing " + String.join(", ", missing));
        }
        final TableDefinitionEntity definition = definitions.findById(target)
                .orElseThrow(() -> refuse("target table '" + target + "' does not exist"));
        definition.requireModifiable();
        requireUsableTable(definition);

        final Map<String, ColumnMappingEntity> byName = new LinkedHashMap<>();
        columnMappings.findByTableNameOrderByOrdinal(target).forEach(column -> byName.put(column.getName(), column));
        final boolean history = spec.keepsHistory();
        final Map<String, PullTarget.Column> mapped = mappedColumns(target, spec, byName, history);
        final List<PullTarget.Column> key = new ArrayList<>();
        for (final String name : spec.write().key()) {
            final PullTarget.Column column = mapped.get(name);
            if (column == null) {
                throw refuse("write.key names '" + name + "', which columns does not map");
            }
            final QueryFieldType type = column.mapping().getType();
            if (type == QueryFieldType.ARRAY || type == QueryFieldType.MAP) {
                throw refuse("write.key names '" + name + "', and a key column cannot be of type " + type.code());
            }
            key.add(column);
        }
        final PullTarget.History versions = history ? historyColumns(target, byName) : null;
        requireOrderingKey(definition, key, versions);
        for (final String name : byName.keySet()) {
            if (!mapped.containsKey(name) && !(history && isVersionColumn(name))) {
                throw refuse("column '" + name + "' of target '" + target + "' is not mapped in columns");
            }
        }
        return new PullTarget(target, List.copyOf(mapped.values()), List.copyOf(key), versions);
    }

    private static void requireUsableTable(TableDefinitionEntity definition) {
        final String name = definition.getName();
        if (definition.getStatus() != TableStatus.ACTIVE) {
            throw refuse("target table '" + name + "' is not active");
        }
        if (definition.getType() != TableType.SOURCE || definition.effectiveWriteMode() != TableWriteMode.UPSERT_BY_KEY) {
            throw refuse("target table '" + name + "' must be a source written upsert_by_key");
        }
        if (definition.getPartitionColumn() != null) {
            throw refuse("target table '" + name + "' has partition_by, and a pull target must not be partitioned:"
                    + " a run is written in one insert that becomes visible at once");
        }
        if (definition.ttl() != null) {
            throw refuse("target table '" + name + "' has a ttl, which would delete rows the source still has");
        }
    }

    private static Map<String, PullTarget.Column> mappedColumns(
            String target, PullSpec spec, Map<String, ColumnMappingEntity> byName, boolean history) {
        final Map<String, PullTarget.Column> mapped = new LinkedHashMap<>();
        for (final PullSpec.Column declared : spec.columns()) {
            final ColumnMappingEntity column = byName.get(declared.column());
            if (column == null) {
                throw refuse("columns maps '" + declared.column() + "', which is not a column of target '" + target + "'");
            }
            if (history && isVersionColumn(declared.column())) {
                throw refuse("columns maps '" + declared.column() + "', which ADAS fills in history mode");
            }
            if (column.getType() == QueryFieldType.OBJECT) {
                throw refuse("column '" + declared.column() + "' is of type object, which a pull pipeline cannot write");
            }
            mapped.put(declared.column(), new PullTarget.Column(column, declared.source()));
        }
        return mapped;
    }

    private static PullTarget.History historyColumns(String target, Map<String, ColumnMappingEntity> byName) {
        final ColumnMappingEntity from = byName.get(PullTarget.VALID_FROM);
        final ColumnMappingEntity to = byName.get(PullTarget.VALID_TO);
        final ColumnMappingEntity origin = byName.get(PullTarget.VALID_FROM_SOURCE);
        if (from == null || from.getType() != QueryFieldType.TIMESTAMP || from.isNullable()) {
            throw refuse("history mode needs a non-nullable timestamp column '" + PullTarget.VALID_FROM + "' in '" + target + "'");
        }
        if (to == null || to.getType() != QueryFieldType.TIMESTAMP || !to.isNullable()) {
            throw refuse("history mode needs a nullable timestamp column '" + PullTarget.VALID_TO + "' in '" + target + "'");
        }
        final boolean holdsOrigin = origin != null && !origin.isNullable() && (origin.getType() == QueryFieldType.STRING
                || origin.getType() == QueryFieldType.ENUM && origin.getEnumValues() != null
                        && origin.getEnumValues().containsAll(SOURCES_OF_VALID_FROM));
        if (!holdsOrigin) {
            throw refuse("history mode needs a non-nullable column '" + PullTarget.VALID_FROM_SOURCE + "' in '" + target
                    + "', a string or an enum holding 'source' and 'observed'");
        }
        return new PullTarget.History(from.getSourceName(), to.getSourceName(), origin.getSourceName());
    }

    private static void requireOrderingKey(
            TableDefinitionEntity definition, List<PullTarget.Column> key, PullTarget.History versions) {
        final List<String> expected = new ArrayList<>(key.stream().map(PullTarget.Column::physical).toList());
        if (versions != null) {
            expected.add(versions.validFrom());
        }
        if (!expected.equals(definition.getOrderingKey())) {
            throw refuse("the ordering_key of target '" + definition.getName() + "' must be " + expected
                    + (versions == null ? ", as write.key declares" : ", write.key followed by valid_from")
                    + ", but it is " + definition.getOrderingKey());
        }
    }

    private static boolean isVersionColumn(String name) {
        return PullTarget.VALID_FROM.equals(name) || PullTarget.VALID_TO.equals(name) || PullTarget.VALID_FROM_SOURCE.equals(name);
    }

    private static void requirePresent(String member, String value) {
        if (StringUtils.isBlank(value)) {
            throw refuse(member + " is required");
        }
    }

    private static void requireMemberPath(String member, String value) {
        if (value != null && (value.length() > MAX_MEMBER_PATH || !MEMBER_PATH.matcher(value).matches())) {
            throw refuse(member + " must be member names joined by dots, at most " + MAX_MEMBER_PATH + " characters");
        }
    }

    private static void requireDuration(String member, String value) {
        if (value != null && PullDuration.parse(value).isEmpty()) {
            throw refuse(member + " must be a whole number followed by s, m or h (e.g. 90s)");
        }
    }

    private static PipelineValidationException refuse(String message) {
        return new PipelineValidationException(message);
    }
}
