package com.epam.aidial.analytics.service.catalog.transfer;

import com.epam.aidial.analytics.configuration.TableLimitsProperties;
import com.epam.aidial.analytics.service.enrichment.PipelineGenerationService;
import com.epam.aidial.analytics.service.enrichment.model.TransformType;
import com.epam.aidial.analytics.service.pipeline.PipelineEntity;
import com.epam.aidial.analytics.service.pipeline.PipelineKind;
import com.epam.aidial.analytics.service.pipeline.PipelineRepository;
import com.epam.aidial.analytics.service.pipeline.PipelineService;
import com.epam.aidial.analytics.service.security.SecurityClaimsExtractor;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.service.table.TableAccessService;
import com.epam.aidial.analytics.service.table.TableAccessService.AccessEntry;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import com.epam.aidial.analytics.web.dto.catalog.BundlePipeline;
import com.epam.aidial.analytics.web.dto.catalog.BundleTable;
import com.epam.aidial.analytics.web.dto.catalog.CatalogBundle;
import com.epam.aidial.analytics.web.dto.pipeline.PipelineRequests.PatchTransformRequest;
import com.epam.aidial.analytics.web.dto.table.CreateTableRequest.ColumnRequest;
import com.epam.aidial.analytics.web.dto.table.DefineSchemaRequest;
import com.epam.aidial.analytics.web.mapper.pipeline.PipelineMapper;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads the {@link ImportTarget} snapshot the planner works from: the tables and pipelines on this environment
 * that the bundle names or depends on (its {@code access} keys included, with {@code include_access}), in bundle shape,
 * and the bundle pipeline names that were in use before.
 *
 * <p>The import endpoints need only {@code TABLE_CREATE}, so what an entry reports as {@code prev} follows the
 * export's visibility rules, never the full objects the planner compares: sensitive columns only with the clearance on
 * that table, no column a column policy hides, nothing for a table the caller may not {@code TABLE_GET}, and no pipeline
 * declaration without {@code REGISTRY_READ}. A table's access entries are read only for an import with
 * {@code include_access}, whose {@code TABLE_GRANT} check runs before this read.
 */
@Component
@RequiredArgsConstructor
class ImportTargetReader {

    /** Envers' {@code revtype} for a deletion. */
    private static final int REVTYPE_DELETE = 2;

    private final TableDefinitionRepository definitions;
    private final PipelineRepository pipelines;
    private final CatalogExportService exportService;
    private final PipelineMapper pipelineMapper;
    private final TableLimitsProperties limits;
    private final JdbcTemplate jdbc;
    private final SecurityModeResolver securityMode;
    private final SecurityClaimsExtractor claims;
    private final SensitiveColumnAccess sensitiveAccess;
    private final TableAccessService tableAccess;
    private final PipelineService pipelineService;
    private final PipelineGenerationService pipelineGenerations;

    @Transactional(readOnly = true)
    public ImportTarget read(CatalogBundle bundle, boolean includeAccess) {
        final Map<String, ImportTarget.Table> tables = new LinkedHashMap<>();
        final Map<String, String> parents = new HashMap<>();
        for (final TableDefinitionEntity definition : definitions.findAllById(tableNames(bundle, includeAccess))) {
            final String name = definition.getName();
            parents.put(name, definition.getSourceTable());
            final boolean visible = sensitiveAccess.mayGet(name);
            final boolean sensitiveVisible = sensitiveAccess.maySeeSensitive(name);
            final Map<String, AccessEntry> access = includeAccess
                    ? tableAccess.entries(definition.getAccess(), definition.getRowPolicies(), definition.getColumnPolicies())
                    : Map.of();
            if (definition.isSystem()) {
                tables.put(name, new ImportTarget.Table(name, definition.getType(), true, definition.getStatus(), null,
                        null, access, false));
            } else {
                final BundleTable full = exportService.bundleTable(definition);
                final ColumnVisibility columnVisibility = sensitiveAccess.visibleColumns(definition);
                final BundleTable prev = visible
                        ? new BundleTable(full.table(), withoutHidden(full.schema(), sensitiveVisible, columnVisibility))
                        : null;
                tables.put(name, new ImportTarget.Table(name, definition.getType(), false, definition.getStatus(), full,
                        prev, access, !columnVisibility.isAll()));
            }
        }
        final Set<String> pipelineNames = new LinkedHashSet<>();
        final Set<String> targets = new LinkedHashSet<>();
        for (final BundlePipeline pipeline : nullSafe(bundle.pipelines())) {
            pipelineNames.add(pipeline.pipeline().name());
            targets.add(pipeline.pipeline().target());
        }
        // The pipeline writing a bundle table too: an update of an enrichment's columns bumps that pipeline's generation.
        nullSafe(bundle.tables()).forEach(table -> targets.add(table.table().name()));
        final Map<String, BundlePipeline> bundled = new LinkedHashMap<>();
        final Set<String> incomplete = new HashSet<>();
        for (final PipelineEntity pipeline : pipelines.findAllById(pipelineNames)) {
            bundled.put(pipeline.getName(), pipelineMapper.toBundle(pipeline));
            if (!pipelineService.isDeclarationComplete(pipeline)) {
                incomplete.add(pipeline.getName());
            }
        }
        final Map<String, String> byTarget = new HashMap<>();
        final Set<String> bumped = new HashSet<>();
        for (final PipelineEntity pipeline : pipelines.findByTargetIn(targets)) {
            byTarget.put(pipeline.getTarget(), pipeline.getName());
            // PipelineGenerationService#onTargetColumnsChanged bumps only an llm pipeline; a Class-1 one re-resolves itself.
            final PatchTransformRequest transform = pipeline.getKind() == PipelineKind.ENRICH
                    ? pipelineMapper.toBundle(pipeline).pipeline().transform() : null;
            if (transform != null && transform.type() == TransformType.LLM) {
                bumped.add(pipeline.getName());
            }
        }
        final Map<String, String> redeclaredSources = redeclaredSources(bundle, bundled, parents);
        final Map<String, List<ImportTarget.Reader>> readers = new HashMap<>();
        for (final BundleTable table : nullSafe(bundle.tables())) {
            final String name = table.table().name();
            final ImportTarget.Table existing = tables.get(name);
            if (table.schema().versionColumn() != null && existing != null && existing.bundle() != null
                    && existing.bundle().schema().versionColumn() == null) {
                readers.put(name, readersOf(name, redeclaredSources));
            }
        }
        final boolean pipelinesVisible = !securityMode.isEnforced() || claims.hasPrivilege(Privilege.REGISTRY_READ);
        return new ImportTarget(tables, bundled, pipelinesVisible, byTarget, bumped, incomplete, reusedNames(pipelineNames),
                (int) definitions.count(), limits.maxTables(), limits.maxColumnsPerTable(), readers);
    }

    /**
     * The table each enabled {@code enrich} pipeline the bundle carries reads as the bundle declares it: its declared input,
     * or its target's parent when it declares none.
     */
    private static Map<String, String> redeclaredSources(CatalogBundle bundle, Map<String, BundlePipeline> existing,
            Map<String, String> parents) {
        final Map<String, String> sources = new LinkedHashMap<>();
        for (final BundlePipeline pipeline : nullSafe(bundle.pipelines())) {
            final BundlePipeline.Declaration declaration = pipeline.pipeline();
            final BundlePipeline stored = existing.get(declaration.name());
            if (stored != null && stored.exportedEnabled() && stored.pipeline().kind() == PipelineKind.ENRICH) {
                final List<String> inputs = nullSafe(declaration.inputs());
                sources.put(declaration.name(), inputs.isEmpty() ? parents.get(declaration.target()) : inputs.getFirst());
            }
        }
        return sources;
    }

    /** The {@code enrich} pipelines reading {@code source} now, then those only the bundle's re-declaration makes read it. */
    private List<ImportTarget.Reader> readersOf(String source, Map<String, String> redeclaredSources) {
        final Map<String, ImportTarget.Reader> readers = new LinkedHashMap<>();
        for (final PipelineEntity pipeline : pipelineGenerations.enrichPipelinesReading(source)) {
            final String name = pipeline.getName();
            readers.put(name, new ImportTarget.Reader(name, true,
                    pipeline.isEnabled() && source.equals(redeclaredSources.getOrDefault(name, source))));
        }
        redeclaredSources.forEach((name, read) -> {
            if (source.equals(read)) {
                readers.putIfAbsent(name, new ImportTarget.Reader(name, false, true));
            }
        });
        return List.copyOf(readers.values());
    }

    /**
     * Every table name the bundle names or that one of its objects depends on and, with {@code includeAccess}, every table
     * its {@code access} keys name, which may be a table only this environment has.
     */
    private static Set<String> tableNames(CatalogBundle bundle, boolean includeAccess) {
        final Set<String> names = new LinkedHashSet<>();
        names.addAll(nullSafe(bundle.requiredSystemTables()));
        if (includeAccess && bundle.access() != null) {
            names.addAll(bundle.access().keySet());
        }
        for (final BundleTable table : nullSafe(bundle.tables())) {
            names.add(table.table().name());
            if (table.table().sourceTable() != null) {
                names.add(table.table().sourceTable());
            }
        }
        for (final BundlePipeline pipeline : nullSafe(bundle.pipelines())) {
            names.addAll(CatalogImportPlanner.dependencies(pipeline.pipeline()));
            names.addAll(CatalogImportPlanner.sqlReadTables(pipeline.pipeline()));
        }
        return names;
    }

    /**
     * The names among {@code candidates} that a deleted pipeline used, counting only one that was enabled at some
     * revision: the Enrichment Runner and the materializer keep state only for a pipeline that ran, and an import's
     * own compensation deletes pipelines that never did.
     */
    private Set<String> reusedNames(Set<String> candidates) {
        if (candidates.isEmpty()) {
            return Set.of();
        }
        final String placeholders = String.join(",", Collections.nCopies(candidates.size(), "?"));
        final Object[] args = new Object[candidates.size() + 1];
        args[0] = REVTYPE_DELETE;
        int i = 1;
        for (final String name : candidates) {
            args[i++] = name;
        }
        return Set.copyOf(jdbc.queryForList("SELECT DISTINCT d.name FROM pipeline_aud d WHERE d.revtype = ? AND d.name IN ("
                + placeholders + ") AND EXISTS (SELECT 1 FROM pipeline_aud e WHERE e.name = d.name AND e.enabled)",
                String.class, args));
    }

    /** {@code schema} without the columns hidden from the caller: sensitive ones without the clearance, and policy-hidden ones. */
    private static DefineSchemaRequest withoutHidden(DefineSchemaRequest schema, boolean sensitiveVisible, ColumnVisibility visibility) {
        if (sensitiveVisible && visibility.isAll()) {
            return schema;
        }
        final List<ColumnRequest> visible = nullSafe(schema.columns()).stream()
                .filter(col -> sensitiveVisible || !Boolean.TRUE.equals(col.sensitive()))
                .filter(col -> visibility.allows(col.name()))
                .toList();
        return new DefineSchemaRequest(visible, schema.orderingKey(), schema.partitionBy(), schema.grainKey(),
                schema.cardinality(), schema.identityColumn(), schema.versionColumn(), schema.ttl(), schema.write());
    }

    private static <T> List<T> nullSafe(List<T> list) {
        return list == null ? List.of() : list;
    }
}
