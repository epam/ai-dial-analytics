package com.epam.aidial.analytics.service.enrichment.support;

import com.epam.aidial.analytics.exception.ColumnNotEntitledException;
import com.epam.aidial.analytics.exception.PipelineValidationException;
import com.epam.aidial.analytics.service.query.CatalogQueryService;
import com.epam.aidial.analytics.service.query.ComputedFields;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.ColumnMappingRepository;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Mirrors the query surface's read-column rule at every pipeline-scoped egress point: a column the calling identity's
 * effective read-column policy excludes — a {@code sensitive} column for a {@code non_sensitive} reader, or a column an
 * explicit list leaves out — must not be read or derived, outside {@code none} mode. Governance already blocks such
 * references at pipeline registration, but re-checking here against the *calling* identity is what stops a
 * least-privilege caller from operating a pipeline an entitled author registered — and it closes the raw-name
 * projection fallback, which would otherwise still select a column that the caller's query model omitted from its
 * bindings. Every refusal is {@code 403 column_not_entitled}.
 *
 * <p>Excluded columns are rejected, never silently stripped: a projection missing the very column a pipeline was
 * written to read would produce a quietly wrong result, so the misconfiguration fails loudly. Shared by the
 * incremental scan, group-input assembly, and the Class-1 materialize path so their behaviour cannot drift apart.
 */
@Component
@RequiredArgsConstructor
public class SensitiveProjectionGuard {

    private final SensitiveColumnAccess sensitiveAccess;
    private final ColumnMappingRepository columns;
    private final CatalogQueryService catalog;

    /**
     * Rejects the operation if {@code projection} includes a column of {@code source} the calling identity's read-column
     * policy excludes.
     *
     * @param operation short label used in the error message (e.g. {@code "scan"})
     * @throws ColumnNotEntitledException (403) if an excluded column is projected
     */
    public void enforce(String source, Collection<String> projection, String operation) {
        enforce(source, projection, operation, "source");
    }

    /**
     * As {@link #enforce(String, Collection, String)}, with {@code kind} naming what {@code source} is in the
     * refusal message. The aggregate pipeline path enforces per <em>owning</em> table, so it reaches this
     * with an enrichment as often as with a source, and calling an enrichment a "source" in the refusal
     * misdescribes the very thing the operator has to go and look at.
     */
    public void enforce(String source, Collection<String> projection, String operation, String kind) {
        enforceVisible(source, projection, operation, kind);
    }

    /**
     * Refuses {@code 403 column_not_entitled} when {@code projection} names a column of {@code table} that the calling
     * identity's read-column policy excludes — under either spelling, each mapped to its catalog column and judged by
     * that column's exposed name, and a computed field by the columns it returns.
     */
    public void enforceVisible(String table, Collection<String> projection, String operation, String kind) {
        final ColumnVisibility visibility = sensitiveAccess.visibleColumns(table);
        if (visibility.isAll()) {
            return;
        }
        final List<ColumnMappingEntity> catalogColumns = columns.findByTableNameOrderByOrdinal(table);
        final Map<String, ColumnMappingEntity> bySpelling = new HashMap<>();
        for (ColumnMappingEntity column : ComputedFields.withComputed(table, catalogColumns)) {
            bySpelling.putIfAbsent(column.getName(), column);
            bySpelling.putIfAbsent(column.getSourceName(), column);
        }
        for (String name : projection) {
            final ColumnMappingEntity column = bySpelling.get(name);
            if (column != null && !visibility.allows(column, catalogColumns)) {
                throw hidden(operation, kind, table, column.getName());
            }
        }
    }

    private static ColumnNotEntitledException hidden(String operation, String kind, String table, String column) {
        return new ColumnNotEntitledException(operation + " of " + kind + " '" + table + "' reads column '" + column
                + "', which the caller's read-column policy excludes"
                + ("enrichment".equals(kind) ? " (an enrichment's columns are governed by its source's access entries)" : ""));
    }

    /**
     * Re-attributes a governed-expression failure that only a caller with an excluded column can see.
     *
     * <p>The check above can only run once an expression has been parsed, because parsing is what reveals
     * which columns it reads — but the SQL front end validates against a schema from which excluded columns are
     * <em>hidden</em>, so such a caller's parse fails first with an unknown-column error. That would surface an
     * entitlement refusal as a 422 "invalid expression", which is both misleading and leaks nothing useful to a
     * legitimate caller.
     *
     * <p>The stored pipeline passed the registration gate under an entitled author, so for a caller from whom a
     * column is excluded a fresh parse failure over that table is attributable to the narrowed view rather than to a
     * malformed pipeline. Re-attributing it to {@link ColumnNotEntitledException} fails closed and keeps the contract
     * honest; an unrestricted caller's failure is returned untouched, so a genuinely broken pipeline (e.g. a source
     * column dropped since registration) still reports accurately to the caller who can act on it.
     *
     * @return the exception to throw — the original one, or a 403 in its place
     */
    public RuntimeException reattribute(String source, String operation, RuntimeException failure) {
        return reattribute(source, operation, failure, false);
    }

    /**
     * As {@link #reattribute(String, String, RuntimeException)}, with {@code includeEnrichments} also treating a column
     * of {@code source}'s ACTIVE enrichments excluded from the caller as grounds for the re-attribution — for a caller
     * whose predicates may name one.
     *
     * <p><b>Only a caller that admits enrichment references may pass true</b> — the aggregate pipeline path
     * and, since pipelines resolve against their read source's entity, every pipeline-scoped read. A caller that
     * refuses enrichment references passes false, because for it the same failure really is a malformed declaration.
     */
    public RuntimeException reattribute(
            String source, String operation, RuntimeException failure, boolean includeEnrichments) {
        // Entitlement is per owning table, so "is anything hidden from this caller?" is asked per table: the read source,
        // and — for a caller whose predicates may name one — each of its enrichments.
        final List<TableDefinitionEntity> enrichments = includeEnrichments ? catalog.activeEnrichmentsOf(source) : List.of();
        if (hides(source) || enrichments.stream().anyMatch(enrichment -> hides(enrichment.getName()))) {
            return new ColumnNotEntitledException(operation + " of source '" + source + "' could not be validated for a "
                    + "caller whose read-column policy excludes some of its columns (or its enrichments')");
        }
        return failure;
    }

    /** Whether the caller's read-column policy excludes one of {@code table}'s columns. */
    private boolean hides(String table) {
        final ColumnVisibility visibility = sensitiveAccess.visibleColumns(table);
        return !visibility.isAll() && columns.findByTableNameOrderByOrdinal(table).stream()
                .anyMatch(column -> !visibility.allows(column.getName()));
    }

    /**
     * {@code table}'s catalog columns and its computed fields: a computed field is projected by name like a column,
     * so the guard judges it like one, by the columns it returns.
     */
    private List<ColumnMappingEntity> fieldsOf(String table) {
        return ComputedFields.withComputed(table, columns.findByTableNameOrderByOrdinal(table));
    }

    /**
     * Runs {@code action} — the parse/analysis of a stored pipeline's governed SQL — with
     * {@link #reattribute} applied to any {@link PipelineValidationException} it raises. Every path that
     * analyses a stored pipeline's SQL against the <em>calling</em> identity's schema view goes through this,
     * so the scan, group assembly, and materialize cannot report the same refusal differently.
     */
    public <T> T reattributing(String source, String operation, Supplier<T> action) {
        return reattributing(source, operation, action, false);
    }

    /**
     * As {@link #reattributing(String, String, Supplier)}, with {@code includeEnrichments} treating an excluded column
     * of {@code source}'s ACTIVE enrichments as grounds for the re-attribution too — for a pipeline-scoped read, which
     * admits enrichment references and so can fail to parse over one.
     */
    public <T> T reattributing(
            String source, String operation, Supplier<T> action, boolean includeEnrichments) {
        try {
            return action.get();
        } catch (PipelineValidationException ex) {
            throw reattribute(source, operation, ex, includeEnrichments);
        }
    }

    /**
     * As {@link #enforce(String, Collection, String)} over a whole <b>entity</b>: the source's own columns under either
     * spelling, <em>and</em> each ACTIVE enrichment's under the qualified flat name a pipeline-scoped read projects
     * them by.
     */
    public void enforceEntity(String source, Collection<String> projection, String operation) {
        enforceVisibleEntity(source, projection, operation);
    }

    /**
     * Refuses {@code 403 column_not_entitled} for a name of {@code projection} — a source column under either spelling,
     * or an active enrichment's under its qualified flat name — that the caller's read-column policy excludes. Returns
     * the active enrichments it judged.
     */
    public List<TableDefinitionEntity> enforceVisibleEntity(String source, Collection<String> projection, String operation) {
        final List<TableDefinitionEntity> enrichments = catalog.activeEnrichmentsOf(source);
        enforceVisible(source, projection, operation, "source");
        for (TableDefinitionEntity enrichment : enrichments) {
            final String owner = enrichment.getName();
            final String prefix = owner + ".";
            final List<String> bare = projection.stream()
                    .filter(name -> name.startsWith(prefix))
                    .map(name -> name.substring(prefix.length()))
                    .toList();
            if (!bare.isEmpty()) {
                final ColumnVisibility visibility = sensitiveAccess.visibleColumns(enrichment);
                final List<ColumnMappingEntity> catalogColumns = columns.findByTableNameOrderByOrdinal(owner);
                for (ColumnMappingEntity column : fieldsOf(owner)) {
                    if (bare.contains(column.getName()) && !visibility.allows(column, catalogColumns)) {
                        throw hidden(operation, "enrichment", owner, prefix + column.getName());
                    }
                }
            }
        }
        return enrichments;
    }
}
