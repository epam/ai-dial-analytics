package com.epam.aidial.analytics.service.table;

import com.epam.aidial.analytics.clickhouse.ClickHouseDdlExecutor;
import com.epam.aidial.analytics.clickhouse.ClickHouseFailures;
import com.epam.aidial.analytics.clickhouse.ClickHouseTableInspector;
import com.epam.aidial.analytics.clickhouse.DdlExecutor;
import com.epam.aidial.analytics.exception.ColumnInColumnPolicyException;
import com.epam.aidial.analytics.exception.ColumnInRowPolicyException;
import com.epam.aidial.analytics.exception.SensitiveClearanceRequiredException;
import com.epam.aidial.analytics.exception.TableBusyException;
import com.epam.aidial.analytics.exception.TableConflictException;
import com.epam.aidial.analytics.exception.TableNotFoundException;
import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.enrichment.support.ProvenanceColumns;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.table.TableDdlRenderer.CreateSpec;
import com.epam.aidial.analytics.service.table.TableDdlRenderer.DdlColumn;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Defines the physical schema of a table and materializes it in a single call
 * ({@code POST /v1/tables/{name}/schema}). Allowed only while the table is <em>not</em> materialized
 * ({@code PENDING}/{@code FAILED}); an already-materialized ({@code ACTIVE}) table is rejected with 409
 * (its columns then evolve via {@link TableSchemaService}). The schema must be complete for the table's
 * kind (a source: at least one column and a non-empty {@code ordering_key}, plus the optional
 * scan-metadata pair {@code identity_column}/{@code version_column} — see {@link ScanMetadataRules}; an
 * enrichment: a {@code grain_key}, and neither scan column) and internally consistent — validated before anything is persisted, so an
 * incomplete/inconsistent request is a 422 that leaves the definition untouched (still
 * {@code PENDING}/{@code FAILED}). On a valid request it persists the columns + keys, issues the single
 * ClickHouse {@code CREATE TABLE} (writer credential), and flips the definition to {@code ACTIVE}; on a
 * ClickHouse failure — including an ambiguous timeout — it undoes any partial table with a best-effort
 * {@code DROP TABLE IF EXISTS} and records {@code FAILED} (retryable by re-posting the schema), never
 * leaving an {@code ACTIVE} definition without a confirmed ClickHouse table.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TableSchemaCreationService {

    private final TableDefinitionRepository definitions;
    private final ColumnMappingRepository columns;
    private final CatalogSchemaWriter writer;
    private final TableCatalogService catalogService;
    private final ClickHouseDdlExecutor ddlExecutor;
    private final TableDdlRenderer ddlRenderer;
    private final ClickHouseTypeMapper typeMapper;
    private final SensitiveColumnAccess sensitiveAccess;
    private final ClickHouseTableInspector inspector;

    /**
     * Defines and materializes a not-yet-materialized table's physical schema. Rejects a {@code system}
     * table (409) and an already-materialized table (409); rejects an incomplete/inconsistent schema
     * (422, nothing persisted). Persists the columns + keys, then issues the ClickHouse
     * {@code CREATE TABLE} and flips to {@code ACTIVE}; on a ClickHouse failure it forces the
     * not-materialized outcome with a best-effort {@code DROP TABLE IF EXISTS}, records {@code FAILED},
     * and rethrows (if the status flip itself fails the row stays {@code PENDING}) — either way it never
     * leaves an {@code ACTIVE} definition without a confirmed ClickHouse table.
     */
    public TableView defineSchema(String name, DefineSchemaInput input) {
        return defineSchema(name, input, ddlExecutor);
    }

    /**
     * {@link #defineSchema(String, DefineSchemaInput)} with the DDL — the {@code CREATE TABLE} and the
     * compensating drop alike — run through {@code executor} instead of the ClickHouse one. Exists for the
     * catalog import's validation pass, which runs this inside a Postgres transaction it rolls back and
     * passes {@link DdlExecutor#NO_OP}, so nothing reaches ClickHouse. Every other caller uses the
     * two-argument form.
     */
    public TableView defineSchema(String name, DefineSchemaInput input, DdlExecutor executor) {
        final TableDefinitionEntity definition = definitions.findById(name)
                .orElseThrow(() -> new TableNotFoundException("table '" + name + "' not found"));
        definition.requireModifiable();
        definition.requireNotMaterialized();
        requireSourceMaterialized(definition);
        requireClearanceForSensitive(name, input);
        ScanMetadataRules.requireDeclarable(definition, input);
        final DefineSchemaInput schema = withInjectedProvenance(definition.getType(), input);
        requireComplete(definition, schema);

        // Persist first (validates internal consistency and rolls back on failure), then materialize.
        // The table is created from what this call wrote, never from a re-read: no lock is held from here to the
        // status flip, so the catalog may already hold a draft saved after it.
        final TableView published = writer.persistSchema(name, schema);
        boolean existedBefore = true;
        CreateSpec spec = null;
        try {
            // The inherited TTL is read from the source's physical table, which a validation pass (NO_OP) does not
            // need: it issues no DDL, and must not fail an import preview over a ClickHouse read. Inside the try,
            // like the CREATE: the schema is committed by now, so a failed read must record FAILED rather than
            // leave a half-defined PENDING row.
            spec = createSpec(published.definition(), published.columns(), executor != DdlExecutor.NO_OP, List.of());
            existedBefore = executor == DdlExecutor.NO_OP || inspector.exists(name);
            executor.execute(ddlRenderer.renderCreate(name, spec));
        } catch (RuntimeException ex) {
            // A CREATE the primary executed is applied, even when the statement then failed waiting for another
            // replica or with an error another replica reported: that replica applies it from the database log. It is
            // never compensated, so a table the other replicas are creating is not dropped from under them.
            if (existedBefore || !tookEffect(name, spec)) {
                if (!existedBefore && ClickHouseFailures.isTableAlreadyExists(ex)) {
                    // Absent when checked, present at the CREATE, and not with this schema: a concurrent define-schema
                    // created it. It is that call's table, so it is neither dropped nor marked FAILED here.
                    throw ex;
                }
                undoCreate(name, executor);
                throw ex;
            }
            log.warn("Table '{}' was created on the primary although the CREATE reported a failure ({}); it is "
                    + "treated as created, and lagging replicas apply it from the database log", name, ex.getMessage());
        }
        try {
            writer.activate(name, schema, published);
        } catch (TableBusyException | TableNotFoundException | ColumnInRowPolicyException | ColumnInColumnPolicyException
                | TableValidationException ex) {
            // Refused, and rolled back, so the row is not ACTIVE: undo the CREATE so the request can be retried as sent, or
            // so a definition deleted meanwhile leaves no table behind. A TableConflictException is not among them: another
            // publish made the table ACTIVE, and the ClickHouse table is that one's.
            undoCreate(name, executor);
            throw ex;
        }
        return catalogService.get(name);
    }

    /**
     * Saves the draft schema of a not-yet-materialized table: the columns and keys replace the stored ones as a whole,
     * with no ClickHouse DDL and no status change. A draft may be incomplete, but what it declares is validated as at
     * publish. Provenance columns are not injected, so a draft reads back as it was sent; {@link #defineSchema} adds them.
     *
     * @return the draft as this call stored it, whatever another save has written since
     */
    public TableView saveDraft(String name, DefineSchemaInput input) {
        final TableDefinitionEntity definition = definitions.findById(name)
                .orElseThrow(() -> new TableNotFoundException("table '" + name + "' not found"));
        definition.requireModifiable();
        definition.requireNotMaterialized();
        requireClearanceForSensitive(name, input);
        ScanMetadataRules.requireDeclarable(definition, input);
        return writer.persistSchema(name, input);
    }

    /** Forces the not-materialized outcome after a CREATE that failed or cannot be recorded: drop, then mark FAILED. */
    private void undoCreate(String name, DdlExecutor executor) {
        safeDrop(name, executor);
        try {
            writer.markStatus(name, TableStatus.FAILED);
        } catch (RuntimeException ignored) {
            // Leave the row PENDING (not queryable); the caller surfaces the original error.
        }
    }

    /**
     * Declaring a column {@code sensitive} needs the {@code TABLE_SENSITIVE} clearance on the table, as it
     * does on a {@code PATCH .../schema} {@code add}: anything touching sensitivity does, and it stops an
     * author creating a column it could not then see. Judged on the caller's own declaration, before
     * provenance injection, since an injected column is the service's declaration rather than the caller's.
     */
    private void requireClearanceForSensitive(String name, DefineSchemaInput input) {
        if (input.columns() == null || sensitiveAccess.maySeeSensitive(name)) {
            return;
        }
        for (final ColumnInput column : input.columns()) {
            if (column.sensitive()) {
                throw new SensitiveClearanceRequiredException("declaring column '" + column.name() + "' sensitive on table '"
                        + name + "' requires TABLE_SENSITIVE on it alongside TABLE_MODIFY");
            }
        }
    }

    /**
     * Appends the provenance columns an <b>enrichment</b> schema did not declare for itself.
     *
     * <p>Four authors have given four different answers on the four live targets — all five columns twice
     * (under two different tags, with two different wordings), two on one, and none at all on the fourth —
     * for columns that mean the same thing everywhere. Injecting them makes that one declaration.
     *
     * <p><b>Injection can only ever add.</b> A provenance name the caller declared is left exactly as
     * declared: not duplicated, not overwritten, not reordered. Both {@code llm} targets declare all five
     * themselves, with their own wording and position, and any existing authoring script replayed against a
     * new table will do the same — so injecting unconditionally would turn every such script into a
     * duplicate-column 422. The missing ones are appended in {@link ProvenanceColumns#DECLARED_ORDER}.
     *
     * <p>Public so the catalog import can count a bundle table's columns after injection, as define-schema
     * does, when it checks the column cap up front.
     *
     * <p><b>Scope: new tables only, and by construction rather than by choice.</b>
     * {@link TableDefinitionEntity#requireNotMaterialized} refuses this endpoint for every already-{@code ACTIVE} table, so
     * there is no "existing tables re-post cleanly" — a table defined before injection keeps its zero
     * provenance columns unless someone patches them in by hand. {@code PATCH .../schema} deliberately does
     * <b>not</b> inject: it is an explicit operation list, and silently widening it into a five-column DDL
     * on a populated table is the opposite of a caller declaring what they want.
     */
    public static DefineSchemaInput withInjectedProvenance(TableType type, DefineSchemaInput input) {
        if (type != TableType.ENRICHMENT) {
            return input;
        }
        final List<ColumnInput> declared = input.columns() == null ? List.of() : input.columns();
        final Set<String> present = declared.stream()
                .flatMap(column -> Stream.of(column.name(), column.sourceName()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        final List<ColumnInput> missing = ProvenanceColumns.canonicalColumns().stream()
                .filter(column -> !present.contains(column.name()))
                .toList();
        if (missing.isEmpty()) {
            return input;
        }
        final List<ColumnInput> columns = new ArrayList<>(declared);
        columns.addAll(missing);
        return new DefineSchemaInput(columns, input.orderingKey(), input.partitionColumn(),
                input.partitionGranularity(), input.grainKey(), input.cardinality(), input.ttl(),
                input.identityColumn(), input.versionColumn());
    }

    /**
     * An enrichment is created over a materialized source only: a draft source may still drop or retype the column the
     * enrichment's grain key and partitioning are rendered from, which nothing refuses before it is {@code ACTIVE}.
     */
    private void requireSourceMaterialized(TableDefinitionEntity definition) {
        if (definition.getType() != TableType.ENRICHMENT) {
            return;
        }
        definitions.findById(definition.getSourceTable()).filter(source -> !source.isMaterialized()).ifPresent(source -> {
            throw new TableConflictException("source_table '" + source.getName() + "' of enrichment '" + definition.getName()
                    + "' is not materialized; materialize it first via POST /v1/tables/{name}/schema");
        });
    }

    /**
     * Completeness gate: a source needs columns and an ordering key, an enrichment needs a grain key.
     * The optional scan-metadata pair is a source's alone ({@link ScanMetadataRules}), and what a declared
     * name must physically be is checked against the request's own columns by
     * {@link ScanMetadataRules#validateSource}.
     */
    private void requireComplete(TableDefinitionEntity definition, DefineSchemaInput input) {
        if (definition.getType() == TableType.ENRICHMENT) {
            if (input.grainKey() == null || input.grainKey().isBlank()) {
                throw new TableValidationException("enrichment '" + definition.getName()
                        + "' requires a grain_key to define its schema");
            }
            return;
        }
        if (input.columns() == null || input.columns().isEmpty()) {
            throw new TableValidationException(
                    "source '" + definition.getName() + "' requires at least one column to define its schema");
        }
        if (input.orderingKey() == null || input.orderingKey().isEmpty()) {
            throw new TableValidationException(
                    "source '" + definition.getName() + "' requires a non-empty ordering_key to define its schema");
        }
    }

    /**
     * The CREATE spec for {@code definition}'s persisted schema (completeness already enforced by the caller).
     * Public for the relayout of an existing enrichment, which creates the aligned copy of a live table from the
     * same spec define-schema would.
     *
     * @param readPhysical  whether an aligned enrichment with no TTL of its own may read its source's physical
     *     TTL to inherit (see {@link InheritedTtl}); false renders it without one
     * @param lookupIndexes columns to carry a lookup index from the start
     */
    public CreateSpec createSpec(TableDefinitionEntity definition, boolean readPhysical, List<String> lookupIndexes) {
        return createSpec(definition, columns.findByTableNameOrderByOrdinal(definition.getName()), readPhysical, lookupIndexes);
    }

    private CreateSpec createSpec(TableDefinitionEntity definition, List<ColumnMappingEntity> cols, boolean readPhysical,
            List<String> lookupIndexes) {
        if (definition.getType() == TableType.ENRICHMENT) {
            return enrichmentSpec(definition, cols, readPhysical, lookupIndexes);
        }
        return sourceSpec(definition, cols);
    }

    private CreateSpec sourceSpec(TableDefinitionEntity definition, List<ColumnMappingEntity> cols) {
        final List<String> orderingKey = definition.getOrderingKey();
        final Map<String, ColumnMappingEntity> declared = new LinkedHashMap<>();
        cols.forEach(col -> declared.put(col.getSourceName(), col));
        for (final String key : orderingKey) {
            final ColumnMappingEntity column = declared.get(key);
            if (column == null) {
                throw new TableValidationException(
                        "ordering_key column '" + key + "' is not a declared column of this table");
            }
            TableColumnRules.requireKeyable("ordering_key", key, column.getType(), column.isNullable());
        }
        if (definition.getPartitionColumn() != null) {
            final ColumnMappingEntity column = declared.get(definition.getPartitionColumn());
            if (column == null) {
                throw new TableValidationException("partition_by column '" + definition.getPartitionColumn()
                        + "' is not a declared column of this table");
            }
            TableColumnRules.requireKeyable("partition_by", definition.getPartitionColumn(), column.getType(),
                    column.isNullable());
        }
        final List<DdlColumn> ddlColumns = new ArrayList<>(cols.size());
        for (final ColumnMappingEntity col : cols) {
            ddlColumns.add(new DdlColumn(col.getSourceName(),
                    typeMapper.toDdlType(col.getType(), col.getElementType(), col.getEnumValues(), col.isNullable())));
        }
        return new CreateSpec(TableType.SOURCE, definition.getWriteMode(), ddlColumns, orderingKey,
                definition.getPartitionColumn(), definition.getPartitionGranularity(),
                ttlDdl(definition, cols, null, List.of()));
    }

    private CreateSpec enrichmentSpec(TableDefinitionEntity definition, List<ColumnMappingEntity> cols,
            boolean readPhysical, List<String> lookupIndexes) {
        final String grainKey = definition.getGrainKey();
        if (grainKey == null) {
            throw new TableValidationException("enrichment '" + definition.getName()
                    + "' requires a grain_key to define its schema");
        }
        final List<ColumnMappingEntity> sourceColumns = columns.findByTableNameOrderByOrdinal(definition.getSourceTable());
        final ColumnMappingEntity sourceColumn = sourceColumn(definition, sourceColumns, grainKey, "grain_key");
        // Not sourceColumn.isNullable(): the grain column added below is rendered non-nullable whatever the
        // source declares, so the enrichment's ORDER BY is never over a Nullable(...) column.
        TableColumnRules.requireKeyable("grain_key", grainKey, sourceColumn.getType(), false);

        // The grain key is a hidden physical column (same name + type as on the source), followed by the
        // enrichment's user columns; the renderer adds the ReplacingMergeTree system columns.
        final List<DdlColumn> ddlColumns = new ArrayList<>(cols.size() + 1);
        ddlColumns.add(new DdlColumn(grainKey,
                typeMapper.toDdlType(sourceColumn.getType(), sourceColumn.getElementType(),
                        sourceColumn.getEnumValues(), false)));
        // The alignment column, when hidden, follows the grain key: like it, a physical column of the source's name
        // and type, non-nullable whatever the source declares. An adopted one is among the user columns already.
        final String alignment = definition.getPartitionColumn();
        if (alignment != null && EnrichmentAlignment.isHidden(alignment, cols)) {
            final ColumnMappingEntity partition = sourceColumn(definition, sourceColumns, alignment, "partition_by");
            ddlColumns.add(new DdlColumn(alignment, typeMapper.toDdlType(partition.getType(),
                    partition.getElementType(), partition.getEnumValues(), false)));
        }
        for (final ColumnMappingEntity col : cols) {
            ddlColumns.add(new DdlColumn(col.getSourceName(),
                    typeMapper.toDdlType(col.getType(), col.getElementType(), col.getEnumValues(), col.isNullable())));
        }
        TableDdlRenderer.TtlDdl ttl = ttlDdl(definition, cols, alignment, sourceColumns);
        boolean dropParts = false;
        if (ttl == null && alignment != null && readPhysical) {
            final InheritedTtl inherited = inspector.engineFull(definition.getSourceTable())
                    .flatMap(engine -> InheritedTtl.parse(engine, alignment))
                    .orElse(null);
            if (inherited != null) {
                ttl = inherited.ttl();
                dropParts = inherited.ttlOnlyDropParts();
            }
        }
        // An enrichment's engine is fixed by its kind, so the *effective* discipline is passed rather than
        // the declared one: the stored column is not caller-settable here and keeps its APPEND default,
        // which would make the spec contradict the engine the renderer goes on to choose.
        return new CreateSpec(TableType.ENRICHMENT, definition.effectiveWriteMode(), ddlColumns,
                List.of(grainKey), alignment, alignment == null ? null : definition.getPartitionGranularity(), ttl,
                dropParts, lookupIndexes);
    }

    private static ColumnMappingEntity sourceColumn(TableDefinitionEntity definition,
            List<ColumnMappingEntity> sourceColumns, String column, String field) {
        return EnrichmentAlignment.physicalColumn(sourceColumns, column)
                .orElseThrow(() -> new TableValidationException(field + " '" + column
                        + "' is not a column of source '" + definition.getSourceTable() + "'"));
    }

    /**
     * The persisted TTL as a renderable clause (null when the table has none), admitting a TTL over the hidden
     * alignment column {@code alignment} (null for none) — a {@code timestamp} or a {@code date} like its column
     * among {@code sourceColumns}, which only a {@code timestamp} wraps.
     */
    private TableDdlRenderer.TtlDdl ttlDdl(TableDefinitionEntity definition, List<ColumnMappingEntity> cols,
            String alignment, List<ColumnMappingEntity> sourceColumns) {
        final TtlInput ttl = definition.ttl();
        if (ttl == null) {
            return null;
        }
        if (ttl.column().equals(alignment) && EnrichmentAlignment.isHidden(alignment, cols)) {
            final ColumnMappingEntity partition = sourceColumn(definition, sourceColumns, alignment, "ttl");
            return new TableDdlRenderer.TtlDdl(ttl.column(), ttl.interval(), ttl.unit(),
                    TableTtlRules.wrapsToDateTime(partition.getType()));
        }
        final ColumnMappingEntity column = EnrichmentAlignment.physicalColumn(cols, ttl.column())
                .orElseThrow(() -> new TableValidationException(
                        "ttl column '" + ttl.column() + "' is not a declared column of this table"));
        return new TableDdlRenderer.TtlDdl(ttl.column(), ttl.interval(), ttl.unit(),
                TableTtlRules.wrapsToDateTime(column.getType()));
    }

    /**
     * Whether this call's {@code CREATE} of {@code name} took effect on the primary: the table exists with every column
     * {@code spec} declares, each with its declared type. A table a concurrent call created with another schema does
     * not count. False when {@code spec} was never built, or when the columns cannot be read.
     */
    private boolean tookEffect(String name, CreateSpec spec) {
        if (spec == null) {
            return false;
        }
        try {
            final Map<String, String> live = inspector.columnTypes(name);
            return !live.isEmpty() && spec.columns().stream()
                    .allMatch(column -> ClickHouseTableInspector.sameType(live.get(column.name()), column.type()));
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /** Best-effort idempotent drop used to undo an ambiguous create; swallows any failure. */
    private void safeDrop(String name, DdlExecutor executor) {
        try {
            executor.execute(ddlRenderer.renderDrop(name));
        } catch (RuntimeException ignored) {
            // ClickHouse may be unreachable (the very reason the create failed); nothing more to do.
        }
    }
}
