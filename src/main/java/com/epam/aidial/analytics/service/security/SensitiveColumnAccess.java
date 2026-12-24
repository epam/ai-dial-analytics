package com.epam.aidial.analytics.service.security;

import com.epam.aidial.analytics.service.query.ComputedFields;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.ColumnMappingRepository;
import com.epam.aidial.analytics.service.table.TableAccess;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import com.epam.aidial.analytics.service.table.TableType;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicyCodec;
import com.epam.aidial.analytics.service.table.grant.GoverningAccess;
import com.epam.aidial.analytics.service.table.grant.TableAccessEvaluator;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicy;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyCodec;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.ProviderRolePrivileges;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.function.SingletonSupplier;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decides, <b>per owning table</b>, whether the current caller may query that table at all and which of its columns
 * its effective <b>read-column policy</b> admits on the query surface. There is no sensitivity clearance: a sensitive
 * column is read exactly when that policy admits it, its classification counting only through a
 * {@code non_sensitive} selector.
 *
 * <p>Each column is judged on its owning table. A queryable entity is a composite — a source flattened with its active
 * enrichments — and an enrichment's read side is its source's ({@code GoverningAccess}), so within one entity every
 * column answers the same read question, each judged on its own classification.
 *
 * <p>This is the one signal the query model consults ({@link
 * com.epam.aidial.analytics.service.query.CatalogQueryService}); because discovery, structured execution, SQL
 * execution, translation and Flight all resolve through that one model, the decisions made here govern every query
 * surface uniformly. <b>Route every new read surface through it</b>, or it bypasses the filter with nothing failing.
 * The table-management surface does not consult it: it shows every column to a caller that may get the table.
 *
 * <p>When security is disabled ({@code security.mode=none}) it fails open. The mode comes from the single {@link
 * SecurityModeResolver}, so this cannot disagree with the HTTP or Flight gate about whether authorization is
 * enforced.
 */
@Component
@RequiredArgsConstructor
public class SensitiveColumnAccess {

    private final TableAccessEvaluator tableAccess;
    private final SecurityModeResolver securityMode;
    private final TableDefinitionRepository definitions;
    private final ColumnMappingRepository columns;
    private final GoverningAccess governing;
    private final SecurityClaimsExtractor claims;
    private final ProviderRolePrivileges rolePrivileges;
    private final RowPolicyCodec rowPolicyCodec;
    private final ColumnPolicyCodec columnPolicyCodec;

    /** Whether the caller may query {@code owningTable}'s rows. */
    public boolean mayRead(String owningTable) {
        return !securityMode.isEnforced() || tableAccess.isAllowed(owningTable, Privilege.TABLE_READ);
    }

    /** Whether the caller may read {@code owningTable}'s definition on the management surface. */
    public boolean mayGet(String owningTable) {
        return !securityMode.isEnforced() || tableAccess.isAllowed(owningTable, Privilege.TABLE_GET);
    }

    /** {@link #visibleColumns(TableDefinitionEntity)} for {@code owningTable} as stored; every column when it does not exist. */
    @Transactional(readOnly = true)
    public ColumnVisibility visibleColumns(String owningTable) {
        if (!securityMode.isEnforced()) {
            return ColumnVisibility.ALL;
        }
        return definitions.findById(owningTable).map(this::visibleColumns).orElse(ColumnVisibility.ALL);
    }

    /**
     * Which of {@code definition}'s own columns the caller's effective read-column policy admits, from the policies of
     * its <b>governing roles</b> on the table — for an enrichment, on its source, naming the enrichment's columns
     * {@code <enrichment>.<column>} and judging each by its own classification:
     *
     * <ul>
     *   <li>its governing roles are those that by themselves confer the read ({@link RowPolicyFilter#readsTable},
     *       {@code *} included); a role that only gets or modifies the table does not govern;</li>
     *   <li>each resolves its own policy: its entry's {@code columns} when present, else its mapped default selector
     *       from the caller's own provider, else {@code non_sensitive}; an entry recorded with {@code read} and no
     *       {@code columns}, as before selectors existed, reads as the catalog migration converts it: {@code all} with
     *       the retired clearance, else {@code non_sensitive}; so does a list of a role the retired key leaves out while
     *       it names one, which loses its sensitive names;</li>
     *   <li>a column is visible when some governing role with no row policy allows it, or every governing role allows
     *       it — so one role's columns are never shown on rows only another role admits;</li>
     *   <li>a caller with no governing role is judged as a {@code non_sensitive} reader; the system identity, which
     *       carries no provider role, and {@code none} mode are not narrowed.</li>
     * </ul>
     *
     * <p>Computed per call against the current classification and never memoised beyond it: Flight and scheduler
     * threads have no request scope, so a table-keyed cache would serve one caller's set to another, and a column
     * marked or unmarked is judged by the next request.
     */
    public ColumnVisibility visibleColumns(TableDefinitionEntity definition) {
        return visibleColumns(definition, () -> columns.findByTableNameOrderByOrdinal(definition.getName()));
    }

    /**
     * {@link #visibleColumns(TableDefinitionEntity)} for a caller that already holds, or can share, the table's current
     * columns: {@code own} supplies them and is asked at most once, and only when a policy needs the classification.
     */
    public ColumnVisibility visibleColumns(TableDefinitionEntity definition, Supplier<List<ColumnMappingEntity>> own) {
        if (!securityMode.isEnforced() || claims.isSystem()) {
            return ColumnVisibility.ALL;
        }
        final Set<String> roles = claims.getProviderRoles();
        final TableDefinitionEntity governed = definition.getType() == TableType.ENRICHMENT ? governing.sourceOf(definition) : definition;
        return governed == null
                ? nonSensitive(definition, own.get())
                : visibleColumns(definition, governed, roles, own);
    }

    /** {@link #visibleColumns(TableDefinitionEntity)} judged on {@code governed}: the table itself, or an enrichment's source. */
    private ColumnVisibility visibleColumns(TableDefinitionEntity definition, TableDefinitionEntity governed, Set<String> roles,
            Supplier<List<ColumnMappingEntity>> columnSupplier) {
        final Supplier<List<ColumnMappingEntity>> ownColumns = SingletonSupplier.of(columnSupplier);
        final boolean enrichment = definition.getType() == TableType.ENRICHMENT;
        final TableAccess access = governed.getAccess();
        final boolean globalRead = claims.getPrivileges().contains(Privilege.TABLE_READ);
        final Map<String, RowPolicy> rowPolicies = rowPolicyCodec.read(governed.getRowPolicies());
        final Map<String, ColumnPolicy> columnPolicies = columnPolicyCodec.read(governed.getColumnPolicies());
        final Map<String, String> selectors = claims.getRoleSelectors();
        final String prefix = enrichment ? definition.getName() + "." : "";
        Set<String> nonSensitive = null;
        final Set<String> union = new HashSet<>();
        Set<String> intersection = null;
        boolean anyGoverning = false;
        for (final String role : roles) {
            if (!RowPolicyFilter.readsTable(role, access, globalRead, rolePrivileges)) {
                continue;
            }
            anyGoverning = true;
            final ColumnPolicy policy = resolve(role, access, columnPolicies, selectors);
            final boolean rowUnrestricted = !rowPolicies.containsKey(role);
            final Set<String> allowed;
            if (ColumnPolicy.ALL_COLUMNS.equals(policy)) {
                if (rowUnrestricted) {
                    return ColumnVisibility.ALL;
                }
                continue;
            } else if (policy.isSelector()) {
                if (nonSensitive == null) {
                    nonSensitive = nonSensitiveNames(ownColumns.get(), prefix);
                }
                allowed = nonSensitive;
            } else if (access != null && !access.legacySensitive().isEmpty() && !access.legacySensitive().contains(role)) {
                // A list the conversion has not reached reads as it converts it: without the names of sensitive columns.
                final Set<String> listed = new HashSet<>(policy.names());
                ownColumns.get().stream().filter(ColumnMappingEntity::isSensitive).forEach(column -> listed.remove(prefix + column.getName()));
                allowed = listed;
            } else {
                allowed = Set.copyOf(policy.names());
            }
            if (rowUnrestricted) {
                union.addAll(allowed);
            }
            if (intersection == null) {
                intersection = new HashSet<>(allowed);
            } else {
                intersection.retainAll(allowed);
            }
        }
        if (!anyGoverning) {
            return nonSensitive(definition, ownColumns.get());
        }
        if (intersection == null) {
            return ColumnVisibility.ALL;
        }
        union.addAll(intersection);
        final Set<String> own = new HashSet<>();
        union.stream().filter(name -> name.startsWith(prefix)).forEach(name -> own.add(name.substring(prefix.length())));
        return new ColumnVisibility(Set.copyOf(own));
    }

    /**
     * Whether only selectors govern the caller's columns of {@code definition}: no list applies, so its visibility is
     * {@link ColumnVisibility#ALL} or exactly the columns not classified sensitive, and how many of them are sensitive
     * tells whether one is hidden without reading them.
     */
    public boolean governedBySelectorsOnly(TableDefinitionEntity definition) {
        if (!securityMode.isEnforced() || claims.isSystem()) {
            return true;
        }
        final TableDefinitionEntity governed = definition.getType() == TableType.ENRICHMENT ? governing.sourceOf(definition) : definition;
        if (governed == null) {
            return true;
        }
        final TableAccess access = governed.getAccess();
        final boolean globalRead = claims.getPrivileges().contains(Privilege.TABLE_READ);
        final Map<String, ColumnPolicy> columnPolicies = columnPolicyCodec.read(governed.getColumnPolicies());
        final Map<String, String> selectors = claims.getRoleSelectors();
        return claims.getProviderRoles().stream()
                .filter(role -> RowPolicyFilter.readsTable(role, access, globalRead, rolePrivileges))
                .allMatch(role -> resolve(role, access, columnPolicies, selectors).isSelector());
    }

    /**
     * Which of a revision snapshot's columns, {@code revisionColumns}, the caller's queries could read under both the
     * snapshot's policies and those of {@code life}, the table's state in the life containing the revision, so a
     * restriction added since the revision, or recorded before column policies existed, still counts, and a later table
     * of the same name has no say. An enrichment's columns are judged on {@code sourceLife}, the source state that speaks
     * for the enrichment's life. A {@code non_sensitive} selector judges the snapshot by the classification its columns
     * had then, and the life by the current one. Without a state, every column is excluded. Names are matched as the
     * snapshot spells them; an old name the life's list does not name is excluded.
     */
    public ColumnVisibility visibleColumnsAtRevision(TableDefinitionEntity snapshot, List<ColumnMappingEntity> revisionColumns,
            TableDefinitionEntity life, TableDefinitionEntity sourceLife) {
        if (!securityMode.isEnforced() || claims.isSystem()) {
            return ColumnVisibility.ALL;
        }
        final Set<String> roles = claims.getProviderRoles();
        final boolean enrichment = snapshot.getType() == TableType.ENRICHMENT;
        if (life == null || enrichment && sourceLife == null) {
            return new ColumnVisibility(Set.of());
        }
        final List<ColumnMappingEntity> atRevision = revisionColumns == null ? List.of() : revisionColumns;
        return visibleColumns(snapshot, enrichment ? sourceLife : snapshot, roles, () -> atRevision)
                .and(visibleColumns(life, enrichment ? sourceLife : life, roles,
                        () -> columns.findByTableNameOrderByOrdinal(life.getName())));
    }

    /**
     * {@code role}'s policy on the governed table: its entry's {@code columns}; for an entry recorded without them
     * before selectors existed, what the catalog migration converts it to, {@code all} with the retired clearance and
     * {@code non_sensitive} with {@code read} alone; otherwise its mapped default, else {@code non_sensitive}, never
     * another provider's selector.
     */
    private static ColumnPolicy resolve(String role, TableAccess access, Map<String, ColumnPolicy> columnPolicies,
            Map<String, String> selectors) {
        final ColumnPolicy stated = columnPolicies.get(role);
        if (stated != null) {
            return stated;
        }
        if (access != null && access.legacySensitive().contains(role)) {
            return ColumnPolicy.ALL_COLUMNS;
        }
        if (access != null && access.rolesFor(Privilege.TABLE_READ).contains(role)) {
            return ColumnPolicy.NON_SENSITIVE_COLUMNS;
        }
        final String mapped = selectors.get(role);
        return mapped == null ? ColumnPolicy.NON_SENSITIVE_COLUMNS : ColumnPolicy.selector(mapped);
    }

    /** What a {@code non_sensitive} reader sees of {@code definition}: its columns not classified sensitive. */
    private static ColumnVisibility nonSensitive(TableDefinitionEntity definition, List<ColumnMappingEntity> ownColumns) {
        return new ColumnVisibility(Set.copyOf(nonSensitiveNames(ownColumns, "")));
    }

    /** The names, {@code prefix}ed, of {@code ownColumns} not classified sensitive. */
    private static Set<String> nonSensitiveNames(List<ColumnMappingEntity> ownColumns, String prefix) {
        final Set<String> names = new HashSet<>();
        ownColumns.stream().filter(column -> !column.isSensitive()).forEach(column -> names.add(prefix + column.getName()));
        return names;
    }

    /**
     * One caller's visible columns of one table, by exposed name (an enrichment's bare, not qualified); {@link #ALL}
     * places no restriction.
     *
     * @param visible the visible names, or {@code null} for every column
     */
    public record ColumnVisibility(Set<String> visible) {

        /** No column hidden by a read-column policy. */
        public static final ColumnVisibility ALL = new ColumnVisibility(null);

        /** Whether the column exposed as {@code column} is visible. */
        public boolean allows(String column) {
            return visible == null || visible.contains(column);
        }

        /**
         * Whether {@code column} — a catalog column or a computed field's transient descriptor ({@link ComputedFields})
         * among {@code columns} — is visible. A computed field is visible exactly when every catalog column whose values
         * it returns is.
         */
        public boolean allows(ColumnMappingEntity column, List<ColumnMappingEntity> columns) {
            if (visible == null) {
                return true;
            }
            if (!ComputedFields.isComputed(column.getTableName() + "." + column.getName())) {
                return allows(column.getName());
            }
            return columns.stream()
                    .filter(candidate -> ComputedFields.ANCHOR.equals(candidate.getSourceName())
                            || ComputedFields.MARKERS.equals(candidate.getSourceName()))
                    .allMatch(candidate -> allows(candidate.getName()));
        }

        /** The columns both this and {@code other} allow. */
        public ColumnVisibility and(ColumnVisibility other) {
            if (other.visible == null) {
                return this;
            }
            if (visible == null) {
                return other;
            }
            final Set<String> both = new HashSet<>(visible);
            both.retainAll(other.visible);
            return new ColumnVisibility(Set.copyOf(both));
        }

        /** Whether no read-column policy restricts the caller here. */
        public boolean isAll() {
            return visible == null;
        }
    }
}
