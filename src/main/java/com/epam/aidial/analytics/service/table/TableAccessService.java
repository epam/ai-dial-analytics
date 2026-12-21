package com.epam.aidial.analytics.service.table;

import com.epam.aidial.analytics.exception.AccessConflictException;
import com.epam.aidial.analytics.exception.EnrichmentFollowsSourceException;
import com.epam.aidial.analytics.exception.SystemTableException;
import com.epam.aidial.analytics.exception.TableNotFoundException;
import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.query.model.FilterNode;
import com.epam.aidial.analytics.service.security.SecurityClaimsExtractor;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicyCodec;
import com.epam.aidial.analytics.service.table.grant.PrivilegeScope;
import com.epam.aidial.analytics.service.table.grant.RoleGenerationCodec;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicy;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyCodec;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyConditions;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyService;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.ProviderRolePrivileges;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A table's access configuration as one entry per raw provider role, {@code {privileges, rows, columns}}: a view over
 * the three per-table documents {@code access} (the grant lists), {@code row_policies} and {@code column_policies}.
 * A {@code PUT} replaces one role's whole entry in all three, a {@code DELETE} removes it from all three; a write that
 * changes the entry bumps the table's access generation and records it as the role's last-change mark, under the
 * definition's row lock. A write conflicts only when its own role changed after the generation it carries (see
 * {@code openspec/specs/table-access-control/spec.md}, "Access configuration generation").
 *
 * <p>Every rule here constrains what may be stored, so it applies in {@code none} mode too. Authorization sits with the
 * callers: the web layer ({@code TABLE_GRANT} on every endpoint) and the catalog transfer, which checks
 * {@code TABLE_GRANT} itself before it calls {@link #portable}, {@link #importEntryFor} or {@link #importEntries}.
 */
@Service
@RequiredArgsConstructor
public class TableAccessService {

    private static final AccessEntry EMPTY = new AccessEntry(List.of(), null, null);

    private static final Set<Privilege> READ_SIDE_GRANTS = EnumSet.of(Privilege.TABLE_GET, Privilege.TABLE_READ);

    private final TableDefinitionRepository definitions;
    private final ColumnMappingRepository columns;
    private final ProviderRolePrivileges providerRolePrivileges;
    private final RowPolicyCodec rowPolicyCodec;
    private final ColumnPolicyCodec columnPolicyCodec;
    private final RowPolicyService rowPolicies;
    private final RowPolicyConditions conditions;
    private final RoleGenerationCodec roleGenerations;

    /** Why a privilege in an entry changes nothing, or the standing warning it carries. */
    public enum IneffectiveReason {

        /** The role already holds the privilege over every table, so the grant adds nothing. */
        ALREADY_GLOBAL("already_global"),

        /** A read for {@code *} with no row policy on a table where other roles carry one: it lifts them all. */
        LIFTS_ROW_POLICIES("lifts_row_policies"),

        /**
         * A read for {@code *} with no row policy whose columns admit, on the table's current columns and classification,
         * a column another role's {@code columns} do not: that restriction no longer hides it from anyone.
         */
        LIFTS_COLUMN_POLICIES("lifts_column_policies"),

        /** A read for {@code *} with no row policy on a table that is not an enrichment: every caller reads every row. */
        EVERYONE_READS_ALL_ROWS("everyone_reads_all_rows"),

        /**
         * A read for {@code *} with no row policy whose columns admit a column classified sensitive now: every caller reads
         * that column's values in every row.
         */
        EVERYONE_READS_SENSITIVE_COLUMNS("everyone_reads_sensitive_columns"),

        /**
         * A read for a role that already reads every table, whose columns differ from its mapped default: it opens no
         * table, but its columns replace that default on this one, so removing it changes what the role reads.
         */
        OVERRIDES_MAPPED_COLUMNS("overrides_mapped_columns");

        private final String code;

        IneffectiveReason(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    /** One privilege that was accepted but changes nothing, or carries a standing warning. */
    public record IneffectiveGrant(String role, Privilege privilege, IneffectiveReason reason, String message) {}

    /**
     * One role's entry: privileges in canonical order, its row policy or {@code null}, and its read-column policy (a
     * selector, or a sorted list) or {@code null}.
     */
    public record AccessEntry(List<Privilege> privileges, RowPolicy rows, ColumnPolicy columns) {

        /** Whether the entry carries nothing, and so is not stored. */
        public boolean isEmpty() {
            return privileges.isEmpty() && rows == null && columns == null;
        }
    }

    /**
     * Every role's entry on a table, sorted by role, the table's access generation, its sensitive columns (informational,
     * see {@link #sensitiveColumns}), and every entry's report in role order.
     */
    public record AccessEntries(long generation, Map<String, AccessEntry> roles, List<String> sensitiveColumns,
            List<IneffectiveGrant> ineffectiveGrants) {}

    /** One role's stored entry, the table's access generation, its sensitive columns, and the entry's report. */
    public record RoleEntry(long generation, String role, AccessEntry entry, List<String> sensitiveColumns,
            List<IneffectiveGrant> ineffectiveGrants) {}

    /** A completed {@code PUT}: the entry as stored, the new generation, the sensitive columns, and its report. */
    public record EntryReplacement(long generation, String role, AccessEntry entry, List<String> sensitiveColumns,
            List<IneffectiveGrant> ineffectiveGrants) {}

    /**
     * A {@code PUT} body as bound. {@code generation} is whatever JSON the client sent (judged here, not at binding);
     * {@code rows} is {@code null} when absent or {@code null}.
     */
    public record EntryRequest(JsonNode generation, List<String> privileges, RowsRequest rows, ColumnPolicy columns) {}

    /** A {@code rows} member as sent: one of {@code filter} and {@code where}. */
    public record RowsRequest(FilterNode filter, String where) {}

    /** What a catalog import did with one role's entry. */
    public enum ImportStatus { CREATED, REPLACED, SKIPPED }

    /** A part of a stored entry an export leaves behind, and the error code a {@code PUT} of it would answer. */
    public record LeftBehind(String role, AccessEntry entry, String error) {}

    /** A table's entries as an export carries them, sorted by role, and what it leaves behind, by role then step. */
    public record PortableAccess(Map<String, AccessEntry> entries, List<LeftBehind> leftBehind) {

        /**
         * The step of {@link #portable} that needs the export's closure: an entry whose column policy names an enrichment
         * {@code skippedEnrichment} accepts is left behind ({@code dependency_skipped}).
         */
        public PortableAccess withoutSkipped(Predicate<String> skippedEnrichment) {
            final Map<String, AccessEntry> kept = new LinkedHashMap<>();
            final List<LeftBehind> behind = new ArrayList<>(leftBehind);
            entries.forEach((role, entry) -> {
                if (enrichmentsNamed(Map.of(role, entry)).stream().anyMatch(skippedEnrichment)) {
                    behind.add(new LeftBehind(role, entry, "dependency_skipped"));
                } else {
                    kept.put(role, entry);
                }
            });
            // Stable, so each role's parts stay in step order, this one last.
            behind.sort(Comparator.comparing(LeftBehind::role));
            return new PortableAccess(kept, List.copyOf(behind));
        }
    }

    /**
     * The {@code error} code a {@code PUT} answers {@code refusal} of its body checks with, or {@code null} when
     * {@code refusal} is not one of them: the one place that names the body checks' refusal types.
     */
    public static String refusalCode(RuntimeException refusal) {
        return switch (refusal) {
            case EnrichmentFollowsSourceException ex -> "enrichment_follows_source";
            case SystemTableException ex -> "table_is_system";
            case TableValidationException ex -> "validation_error";
            default -> null;
        };
    }

    /** Every role's entry on {@code table}, each reported on as stored now. */
    @Transactional(readOnly = true)
    public AccessEntries list(String table) {
        final TableDefinitionEntity definition = require(table);
        final Map<String, AccessEntry> entries = entries(definition);
        final Map<String, Boolean> stored = storedColumns(definition.getName());
        final List<IneffectiveGrant> report = new ArrayList<>();
        entries.forEach((role, entry) -> report.addAll(reportIneffective(definition, entries, stored, role, entry)));
        return new AccessEntries(definition.getAccessGeneration(), entries, sensitiveColumns(stored), List.copyOf(report));
    }

    /**
     * {@code role}'s entry on {@code table}, the role trimmed.
     *
     * @throws TableNotFoundException when the table does not exist or the role has no entry on it (404)
     */
    @Transactional(readOnly = true)
    public RoleEntry get(String table, String role) {
        final TableDefinitionEntity definition = require(table);
        final String key = StringUtils.trimToEmpty(role);
        final Map<String, AccessEntry> entries = entries(definition);
        final AccessEntry entry = entries.get(key);
        if (entry == null) {
            throw noEntry(table, key);
        }
        final Map<String, Boolean> stored = storedColumns(definition.getName());
        return new RoleEntry(definition.getAccessGeneration(), key, entry, sensitiveColumns(stored),
                reportIneffective(definition, entries, stored, key, entry));
    }

    /**
     * Replaces {@code role}'s whole entry on {@code table}, checked in the order the spec lists under the row lock. A
     * request that would store exactly the entry the role has answers with it and writes nothing, whatever generation it
     * carries, so a retry is safe. Otherwise the generation must not be above the table's nor older than the role's last
     * change ({@code 409 access_conflict}); the entry is then written, the generation bumped and the role marked.
     */
    @Transactional
    public EntryReplacement put(String table, String role, EntryRequest request) {
        final TableDefinitionEntity definition = lock(table);
        requireNoReadSideOnEnrichment(definition, request);
        final long generation = requireGeneration(request.generation());
        final String key = StringUtils.trimToEmpty(role);
        // The remaining checks run now, so the unchanged case compares a validated entry, but a refusal is reported only
        // after the conflict check, which the spec orders first.
        final Map<String, Boolean> columnsNow = storedColumns(definition.getName());
        AccessEntry entry = null;
        RuntimeException refusal = null;
        try {
            entry = validated(definition, role, request, () -> columnsNow.keySet());
        } catch (RuntimeException ex) {
            if (refusalCode(ex) == null) {
                throw ex;
            }
            refusal = ex;
        }
        final Map<String, AccessEntry> stored = entries(definition);
        if (entry != null && entry.equals(stored.getOrDefault(key, EMPTY))) {
            return new EntryReplacement(definition.getAccessGeneration(), key, entry, sensitiveColumns(columnsNow),
                    reportIneffective(definition, stored, columnsNow, key, entry));
        }
        requireNoConflict(definition, key, generation);
        if (refusal != null) {
            throw refusal;
        }
        write(definition, key, entry);
        bump(definition, key);
        return new EntryReplacement(definition.getAccessGeneration(), key, entry, sensitiveColumns(columnsNow),
                reportIneffective(definition, entries(definition), columnsNow, key, entry));
    }

    /**
     * Removes {@code role}'s entry on {@code table}, bumps the generation and marks the role. With a {@code generation}
     * the removal is conditional on it as a {@code PUT} is; without one it is not.
     *
     * @throws TableNotFoundException when the table does not exist or the role has no entry on it (404)
     */
    @Transactional
    public void delete(String table, String role, String generation) {
        final TableDefinitionEntity definition = lock(table);
        final Long expected = generation == null ? null : requireGeneration(generation);
        final String key = StringUtils.trimToEmpty(role);
        if (!entries(definition).containsKey(key)) {
            throw noEntry(table, key);
        }
        if (expected != null) {
            requireNoConflict(definition, key, expected);
        }
        write(definition, key, EMPTY);
        bump(definition, key);
    }

    /**
     * The entry a {@code PUT} of {@code body} for {@code role} would store on {@code definition}, or the {@code PUT}'s
     * refusal: the enrichment check, then the body checks, with no lock, generation or conflict check. Deliberately not
     * {@code @Transactional}: an export calls it inside its read-only transaction and expects refusals, which escaping a
     * transactional proxy would mark that transaction rollback-only.
     */
    public AccessEntry entryFor(TableDefinitionEntity definition, String role, EntryRequest body) {
        return entryFor(definition, role, body, () -> storedColumns(definition.getName()).keySet());
    }

    private AccessEntry entryFor(TableDefinitionEntity definition, String role, EntryRequest body, Supplier<Set<String>> columnNames) {
        requireNoReadSideOnEnrichment(definition, body);
        return validated(definition, role, body, columnNames);
    }

    /**
     * As {@link #entryFor}, refusing an entry with no privilege and no policy: a {@code PUT} of one removes the role,
     * and an import never removes an entry.
     */
    public AccessEntry importEntryFor(TableDefinitionEntity definition, String role, EntryRequest body) {
        final AccessEntry entry = entryFor(definition, role, body);
        if (entry.isEmpty()) {
            throw new TableValidationException("the entry of role '" + StringUtils.trimToEmpty(role) + "' on table '"
                    + definition.getName() + "' carries no privilege and no policy, and an import never removes an entry; "
                    + "remove one with DELETE /v1/tables/{name}/access?role=");
        }
        return entry;
    }

    /**
     * Writes a catalog import's entries, {@code table -> role -> body}, in one transaction: each table locked in the
     * codebase's lock order (enrichments before sources, then by name), each entry checked as {@link #importEntryFor}
     * does, an entry equal to the stored one left as it is, and every other one written with the generation and the
     * role's mark moved as a {@code PUT} would, with no client generation. Roles the map does not name keep their entry.
     *
     * @return per table and trimmed role, what was done
     */
    @Transactional
    public Map<String, Map<String, ImportStatus>> importEntries(Map<String, Map<String, EntryRequest>> bodies) {
        // The lock order comes from a projection: loading the rows first would make each lock below return the
        // stale managed copy, and the write would then overwrite a change committed in between.
        final List<TableDefinitionRepository.NameAndType> found = definitions.findTypes(bodies.keySet());
        if (found.size() != bodies.size()) {
            final Set<String> missing = new TreeSet<>(bodies.keySet());
            found.forEach(table -> missing.remove(table.getName()));
            throw new TableNotFoundException("table '" + missing.iterator().next() + "' not found");
        }
        final List<String> order = found.stream()
                .sorted(Comparator.<TableDefinitionRepository.NameAndType>comparingInt(table -> table.getType() == TableType.ENRICHMENT ? 0 : 1)
                        .thenComparing(TableDefinitionRepository.NameAndType::getName))
                .map(TableDefinitionRepository.NameAndType::getName)
                .toList();
        // Every row is locked before any entry is checked: a check may load other definitions (a `where` translation
        // reads the catalog), and a row loaded that way before its own lock would be returned stale by the lock.
        final Map<String, TableDefinitionEntity> locked = new LinkedHashMap<>();
        for (final String table : order) {
            locked.put(table, lock(table));
        }
        final Map<String, Map<String, ImportStatus>> statuses = new TreeMap<>();
        for (final Map.Entry<String, TableDefinitionEntity> lockedTable : locked.entrySet()) {
            final String table = lockedTable.getKey();
            final TableDefinitionEntity definition = lockedTable.getValue();
            final Map<String, ImportStatus> tableStatuses = new TreeMap<>();
            for (final Map.Entry<String, EntryRequest> roleEntry : new TreeMap<>(bodies.get(table)).entrySet()) {
                final String key = StringUtils.trimToEmpty(roleEntry.getKey());
                final AccessEntry entry = importEntryFor(definition, key, roleEntry.getValue());
                final AccessEntry stored = entries(definition).get(key);
                if (entry.equals(stored)) {
                    tableStatuses.put(key, ImportStatus.SKIPPED);
                    continue;
                }
                write(definition, key, entry);
                bump(definition, key);
                tableStatuses.put(key, stored == null ? ImportStatus.CREATED : ImportStatus.REPLACED);
            }
            statuses.put(table, tableStatuses);
        }
        // A later native read in the same transaction (the arm-time row-policy check) must see these writes.
        definitions.flush();
        return statuses;
    }

    /**
     * The ineffective-grant report of {@code role}'s stored entry on {@code table}, judged on the table's entries as
     * stored now, as a {@code PUT} of that entry would return it; empty when the role has no entry. Joins the caller's
     * transaction, if any.
     */
    public List<IneffectiveGrant> ineffectiveGrants(String table, String role) {
        final TableDefinitionEntity definition = require(table);
        final Map<String, AccessEntry> entries = entries(definition);
        final AccessEntry entry = entries.get(role);
        return entry == null ? List.of() : reportIneffective(definition, entries, storedColumns(definition.getName()), role, entry);
    }

    /**
     * {@code definition}'s stored entries reduced to what a {@code PUT} on this ADAS accepts now, in the order of
     * {@code openspec/specs/catalog-export-import/spec.md} ("Access export"): an enrichment keeps only {@code write} and
     * {@code modify}; a {@code *} entry and every entry of a system table drop {@code write} and {@code modify}; what a
     * {@code PUT}'s body checks still refuse is left behind; an emptied entry is omitted. Every removed part is reported,
     * by role and then in step order. The step that needs the closure, an entry naming a skipped enrichment, is
     * {@link PortableAccess#withoutSkipped}. Not {@code @Transactional}, as {@link #entryFor}.
     */
    public PortableAccess portable(TableDefinitionEntity definition) {
        final Map<String, AccessEntry> kept = new LinkedHashMap<>();
        final List<LeftBehind> leftBehind = new ArrayList<>();
        final Map<String, AccessEntry> entries = entries(definition);
        // Looked up once for every role's column policy, and only when one has a policy.
        final Set<String> names = entries.values().stream().anyMatch(entry -> entry.columns() != null)
                ? storedColumns(definition.getName()).keySet() : Set.of();
        final Supplier<Set<String>> columnNames = () -> names;
        for (final Map.Entry<String, AccessEntry> stored : entries.entrySet()) {
            final String role = stored.getKey();
            AccessEntry entry = stored.getValue();
            if (definition.getType() == TableType.ENRICHMENT) {
                final AccessEntry readSide = new AccessEntry(entry.privileges().stream().filter(READ_SIDE_GRANTS::contains).toList(),
                        entry.rows(), entry.columns());
                entry = new AccessEntry(entry.privileges().stream().filter(PrivilegeScope::isModifying).toList(), null, null);
                leaveBehind(definition, role, readSide, leftBehind, columnNames);
            }
            if (definition.isSystem() || SecurityClaimsExtractor.ANYONE.equals(role)) {
                final AccessEntry modifying = new AccessEntry(entry.privileges().stream().filter(PrivilegeScope::isModifying).toList(),
                        null, null);
                entry = new AccessEntry(entry.privileges().stream().filter(privilege -> !PrivilegeScope.isModifying(privilege)).toList(),
                        entry.rows(), entry.columns());
                leaveBehind(definition, role, modifying, leftBehind, columnNames);
            }
            if (!entry.isEmpty()) {
                try {
                    entry = entryFor(definition, role, body(entry), columnNames);
                } catch (RuntimeException ex) {
                    final String error = refusalCode(ex);
                    if (error == null) {
                        throw ex;
                    }
                    leftBehind.add(new LeftBehind(role, entry, error));
                    entry = EMPTY;
                }
            }
            if (!entry.isEmpty()) {
                kept.put(role, entry);
            }
        }
        return new PortableAccess(kept, List.copyOf(leftBehind));
    }

    /** The enrichments the column policies of {@code entries} name, as {@code <enrichment>.<column>}. */
    public static Set<String> enrichmentsNamed(Map<String, AccessEntry> entries) {
        final Set<String> named = new TreeSet<>();
        entries.values().forEach(entry -> {
            if (entry.columns() != null) {
                entry.columns().listed().stream().filter(name -> name.indexOf('.') > 0)
                        .forEach(name -> named.add(name.substring(0, name.indexOf('.'))));
            }
        });
        return named;
    }

    /** {@code entry} as a {@code PUT} body, with no generation. */
    public static EntryRequest body(AccessEntry entry) {
        return new EntryRequest(null, entry.privileges().stream().map(PrivilegeScope::grantKey).toList(),
                entry.rows() == null ? null : new RowsRequest(entry.rows().filter(), null), entry.columns());
    }

    /** Records {@code part} as left behind, with the code a {@code PUT}'s body checks give it, unless it is empty. */
    private void leaveBehind(TableDefinitionEntity definition, String role, AccessEntry part, List<LeftBehind> leftBehind,
            Supplier<Set<String>> columnNames) {
        if (part.isEmpty()) {
            return;
        }
        String error = "validation_error";
        try {
            entryFor(definition, role, body(part), columnNames);
        } catch (RuntimeException ex) {
            error = refusalCode(ex);
            if (error == null) {
                throw ex;
            }
        }
        leftBehind.add(new LeftBehind(role, part, error));
    }

    /**
     * The entry a {@code PUT} would store: the role, then the system refusal, then the remaining body checks, a
     * {@code read} without {@code columns} among them. {@code columnNames} supplies what a column list may name
     * ({@link #storedColumns}).
     */
    private AccessEntry validated(TableDefinitionEntity definition, String role, EntryRequest request, Supplier<Set<String>> columnNames) {
        final String table = definition.getName();
        final String grantee = RowPolicyService.requireRole(role);
        final List<String> sentPrivileges = request.privileges() == null ? List.of() : request.privileges();
        if (definition.isSystem() && sentPrivileges.stream().map(StringUtils::trimToEmpty).anyMatch(key -> key.equals("write") || key.equals("modify"))) {
            throw new SystemTableException("table '" + table + "' is system-owned; an entry on it may not carry 'write' or "
                    + "'modify', because every modifying operation on it is refused regardless of any grant");
        }
        final List<Privilege> privileges = privileges(grantee, sentPrivileges);
        if (privileges.contains(Privilege.TABLE_READ) && request.columns() == null) {
            throw new TableValidationException("the entry of role '" + grantee + "' carries 'read', so it must state its "
                    + "'columns': {\"selector\": \"all\"}, {\"selector\": \"non_sensitive\"} or a list of column names");
        }
        final RowPolicy rows = rows(table, grantee, request.rows());
        final ColumnPolicy columnPolicy = columnPolicy(definition, grantee, request.columns(), columnNames);
        return new AccessEntry(privileges, rows, columnPolicy);
    }

    /** Moves the table's generation on by one and records it as {@code role}'s last change. */
    private void bump(TableDefinitionEntity definition, String role) {
        definition.setAccessGeneration(definition.getAccessGeneration() + 1);
        definition.setAccessRoleGenerations(roleGenerations.mark(definition.getAccessRoleGenerations(), List.of(role),
                definition.getAccessGeneration()));
    }

    /** Every role's entry assembled from the three documents, sorted by role. */
    public Map<String, AccessEntry> entries(TableAccess access, String rowPoliciesJson, String columnPoliciesJson) {
        final Map<String, RowPolicy> policies = rowPolicyCodec.read(rowPoliciesJson);
        final Map<String, ColumnPolicy> columnPolicies = columnPolicyCodec.read(columnPoliciesJson);
        final Set<String> roles = new TreeSet<>(policies.keySet());
        roles.addAll(columnPolicies.keySet());
        if (access != null) {
            PrivilegeScope.GRANTABLE.forEach(privilege -> roles.addAll(access.rolesFor(privilege)));
        }
        final Map<String, AccessEntry> entries = new LinkedHashMap<>();
        for (final String role : roles) {
            entries.put(role, new AccessEntry(storedPrivileges(access, role), policies.get(role), columnPolicies.get(role)));
        }
        return entries;
    }

    private Map<String, AccessEntry> entries(TableDefinitionEntity definition) {
        return entries(definition.getAccess(), definition.getRowPolicies(), definition.getColumnPolicies());
    }

    private static List<Privilege> storedPrivileges(TableAccess access, String role) {
        final List<Privilege> held = new ArrayList<>();
        if (access != null) {
            for (final Privilege privilege : PrivilegeScope.GRANTABLE) {
                if (access.rolesFor(privilege).contains(role)) {
                    held.add(privilege);
                }
            }
        }
        return held;
    }

    /**
     * Writes {@code entry} for {@code role} into each of the three documents whose decoded value for the role changes.
     * An empty entry removes the role from all three.
     */
    private void write(TableDefinitionEntity definition, String role, AccessEntry entry) {
        final TableAccess stored = definition.getAccess() == null ? new TableAccess() : definition.getAccess();
        if (!Set.copyOf(storedPrivileges(stored, role)).equals(Set.copyOf(entry.privileges()))) {
            final TableAccess updated = new TableAccess();
            for (final Privilege privilege : PrivilegeScope.GRANTABLE) {
                final List<String> list = new ArrayList<>(stored.rolesFor(privilege));
                list.removeIf(role::equals);
                if (entry.privileges().contains(privilege)) {
                    list.add(role);
                }
                updated.setRolesFor(privilege, list);
            }
            definition.setAccess(updated);
        }
        final Map<String, RowPolicy> policies = new TreeMap<>(rowPolicyCodec.read(definition.getRowPolicies()));
        if (!Objects.equals(policies.get(role), entry.rows())) {
            if (entry.rows() == null) {
                policies.remove(role);
            } else {
                policies.put(role, entry.rows());
            }
            definition.setRowPolicies(rowPolicyCodec.write(policies));
        }
        final Map<String, ColumnPolicy> columnPolicies = new TreeMap<>(columnPolicyCodec.read(definition.getColumnPolicies()));
        if (!Objects.equals(columnPolicies.get(role), entry.columns())) {
            if (entry.columns() == null) {
                columnPolicies.remove(role);
            } else {
                columnPolicies.put(role, entry.columns());
            }
            definition.setColumnPolicies(columnPolicyCodec.write(columnPolicies));
        }
    }

    /**
     * Refuses, on the body as sent, a read-side privilege or a non-null {@code rows} or {@code columns} on an
     * enrichment, whose read side, rows and columns are its source's.
     */
    private static void requireNoReadSideOnEnrichment(TableDefinitionEntity definition, EntryRequest request) {
        if (definition.getType() != TableType.ENRICHMENT) {
            return;
        }
        final List<String> sent = request.privileges() == null ? List.of() : request.privileges();
        final boolean readSide = sent.stream().map(StringUtils::trimToEmpty)
                .anyMatch(key -> READ_SIDE_GRANTS.stream().anyMatch(privilege -> PrivilegeScope.grantKey(privilege).equals(key)));
        final String what = readSide ? "a get or read grant" : request.rows() != null ? "a row policy"
                : request.columns() != null ? "a column policy" : null;
        if (what != null) {
            throw new EnrichmentFollowsSourceException("table '" + definition.getName() + "' is an enrichment; its read-side "
                    + "access, rows and columns are its source's, so its entry takes no " + what + ". Configure its source '"
                    + definition.getSourceTable() + "' instead");
        }
    }

    /** A {@code PUT}'s generation as a JSON integer within a signed 64-bit range ({@code 422} otherwise). */
    private static long requireGeneration(JsonNode generation) {
        if (generation == null || generation.isNull()) {
            throw new TableValidationException("'generation' is required: send the generation of the access you read");
        }
        if (!generation.isIntegralNumber() || !generation.canConvertToLong()) {
            throw new TableValidationException("'generation' must be an integer");
        }
        return generation.longValue();
    }

    /** A {@code DELETE}'s optional {@code generation} query value as a signed 64-bit integer ({@code 422} otherwise). */
    private static long requireGeneration(String generation) {
        try {
            return Long.parseLong(generation);
        } catch (NumberFormatException ex) {
            throw new TableValidationException("'generation' must be an integer");
        }
    }

    /**
     * Refuses {@code 409 access_conflict} a write carrying a generation the caller cannot have read (above the table's)
     * or one older than {@code role}'s last change. A change to another role since the read does not conflict.
     */
    private void requireNoConflict(TableDefinitionEntity definition, String role, long generation) {
        if (generation > definition.getAccessGeneration()
                || roleGenerations.markOf(definition.getAccessRoleGenerations(), role) > generation) {
            // No generation is named, neither the current nor the sent one: the caller must re-read and reapply.
            throw new AccessConflictException("the access entry of role '" + role + "' on table '" + definition.getName()
                    + "' has changed since you read it; read it again and reapply your change");
        }
    }

    /** The sent privileges as grantable privileges, de-duplicated in canonical order; an unknown one is {@code 422}. */
    private static List<Privilege> privileges(String role, List<String> sent) {
        final Set<Privilege> held = EnumSet.noneOf(Privilege.class);
        for (final String value : sent) {
            final String key = StringUtils.trimToEmpty(value);
            final Privilege privilege = PrivilegeScope.GRANTABLE.stream()
                    .filter(candidate -> PrivilegeScope.grantKey(candidate).equals(key))
                    .findFirst()
                    .orElseThrow(() -> new TableValidationException("'" + value + "' is not a grantable privilege; an entry's "
                            + "privileges are get, read, write and modify, and which columns a reader reads is its "
                            + "'columns'"));
            if (SecurityClaimsExtractor.ANYONE.equals(role) && PrivilegeScope.isModifying(privilege)) {
                throw new TableValidationException("'" + SecurityClaimsExtractor.ANYONE + "' stands for every authenticated "
                        + "caller and may carry only get and read, not '" + key + "'");
            }
            held.add(privilege);
        }
        return PrivilegeScope.GRANTABLE.stream().filter(held::contains).toList();
    }

    /** The row policy as it will be stored, or {@code null}; translated from {@code where} and validated. */
    private RowPolicy rows(String table, String role, RowsRequest rows) {
        if (rows == null) {
            return null;
        }
        if ((rows.filter() == null) == (rows.where() == null)) {
            throw new TableValidationException("'rows' takes exactly one of 'filter' and 'where'; to let role '" + role
                    + "' read every row, send 'rows': null");
        }
        final FilterNode filter = rows.where() == null ? rows.filter() : conditions.toFilter(table, rows.where());
        return rowPolicies.validate(table, role, new RowPolicy(filter));
    }

    /**
     * The column policy as it will be stored, or {@code null}: a selector, {@code all} or {@code non_sensitive}, kept as
     * written; or a non-empty list of the exposed names of the table's catalog columns and of
     * {@code <enrichment>.<column>} for its enrichments' columns, matched case-sensitively, de-duplicated and sorted.
     * Validated against the stored columns, whatever the writing caller may see.
     */
    private static ColumnPolicy columnPolicy(TableDefinitionEntity definition, String role, ColumnPolicy policy,
            Supplier<Set<String>> columnNames) {
        if (policy == null) {
            return null;
        }
        if (policy.isSelector()) {
            if (!ColumnPolicy.SELECTORS.contains(policy.selector())) {
                throw new TableValidationException("the column policy of role '" + role + "' names selector '"
                        + policy.selector() + "'; a selector is 'all' or 'non_sensitive'");
            }
            return policy;
        }
        if (policy.names().isEmpty()) {
            throw new TableValidationException("'columns' must not be empty: a role meant to see no column should not "
                    + "read the table");
        }
        final Set<String> stored = columnNames.get();
        for (final String name : policy.names()) {
            if (StringUtils.isBlank(name) || !stored.contains(name)) {
                throw new TableValidationException("the column policy of role '" + role + "' names '" + name + "', which is "
                        + "not a column of table '" + definition.getName() + "' or of one of its enrichments (named "
                        + "'<enrichment>.<column>')");
            }
        }
        return ColumnPolicy.list(policy.names());
    }

    /**
     * Every name a column policy on {@code table} may list — its own columns' exposed names and its enrichments'
     * qualified ones — each with whether its column is classified sensitive now.
     */
    private Map<String, Boolean> storedColumns(String table) {
        final Map<String, Boolean> names = new HashMap<>();
        columns.findByTableNameOrderByOrdinal(table).forEach(column -> names.put(column.getName(), column.isSensitive()));
        for (final TableDefinitionEntity enrichment : definitions.findBySourceTable(table)) {
            columns.findByTableNameOrderByOrdinal(enrichment.getName())
                    .forEach(column -> names.put(enrichment.getName() + "." + column.getName(), column.isSensitive()));
        }
        return names;
    }

    /** The access response's informational {@code sensitive_columns}: the names of {@code stored} classified sensitive, sorted. */
    private static List<String> sensitiveColumns(Map<String, Boolean> stored) {
        return List.copyOf(new TreeSet<>(stored.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList()));
    }

    /**
     * Reports, without failing, each privilege of {@code role}'s stored entry that changes nothing, and each standing
     * warning, judged against the table's stored {@code entries} and its columns and classification now,
     * {@code stored}. Refusing would block a legitimate intermediate state; saying nothing would leave the operator to
     * discover it from a query result.
     */
    private List<IneffectiveGrant> reportIneffective(TableDefinitionEntity definition, Map<String, AccessEntry> entries,
            Map<String, Boolean> stored, String role, AccessEntry entry) {
        final List<IneffectiveGrant> report = new ArrayList<>();
        final List<String> policyRoles = entries.entrySet().stream().filter(e -> e.getValue().rows() != null).map(Map.Entry::getKey).toList();
        // An entry recorded with read and no columns before selectors existed reads as the catalog migration converts it.
        final boolean cleared = definition.getAccess() != null && definition.getAccess().legacySensitive().contains(role);
        final ColumnPolicy everyoneColumns = entry.columns() != null ? entry.columns()
                : cleared ? ColumnPolicy.ALL_COLUMNS : ColumnPolicy.NON_SENSITIVE_COLUMNS;
        final List<String> liftedColumnRoles = entries.entrySet().stream()
                .filter(e -> !e.getKey().equals(role) && e.getValue().columns() != null
                        && admitsBeyond(everyoneColumns, e.getValue().columns(), stored))
                .map(Map.Entry::getKey).toList();
        for (final Privilege privilege : entry.privileges()) {
            final boolean everyoneReads = privilege == Privilege.TABLE_READ && SecurityClaimsExtractor.ANYONE.equals(role) && entry.rows() == null;
            if (everyoneReads && !policyRoles.isEmpty()) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.LIFTS_ROW_POLICIES,
                        "table '" + definition.getName() + "' has row policies for " + policyRoles + " and none for '"
                                + role + "'; every caller carries '" + role + "', which now reads with no policy, so "
                                + "those policies confine no one. Give '" + role + "' a row policy to keep them"));
            }
            if (everyoneReads && !liftedColumnRoles.isEmpty()) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.LIFTS_COLUMN_POLICIES,
                        "table '" + definition.getName() + "' has column policies for " + liftedColumnRoles + " that hide "
                                + "a column the columns of '" + role + "' admit; every caller carries '" + role + "', which "
                                + "reads with no row restriction, so those policies no longer hide it from anyone. Give '"
                                + role + "' rows or narrower columns to keep them"));
            }
            if (everyoneReads && definition.getType() != TableType.ENRICHMENT) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.EVERYONE_READS_ALL_ROWS,
                        "every authenticated caller carries '" + role + "', which reads table '" + definition.getName()
                                + "' with no row policy, so every caller reads every row. Give '" + role + "' a row policy "
                                + "unless the table is meant to be readable by everyone"));
            }
            final List<String> sensitiveAdmitted = everyoneReads && definition.getType() != TableType.ENRICHMENT ? stored.entrySet().stream()
                    .filter(column -> column.getValue() && everyoneColumns.admits(column.getKey(), true))
                    .map(Map.Entry::getKey).sorted().toList() : List.of();
            if (!sensitiveAdmitted.isEmpty()) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.EVERYONE_READS_SENSITIVE_COLUMNS,
                        "every authenticated caller carries '" + role + "', whose columns on table '" + definition.getName()
                                + "' admit the sensitive columns " + sensitiveAdmitted + " with no row policy, so every caller "
                                + "reads their values in every row. Give '" + role + "' narrower columns or a row policy "
                                + "unless they are meant to be readable by everyone"));
            }
            if (everyoneReads && (!policyRoles.isEmpty() || !liftedColumnRoles.isEmpty())) {
                continue;
            }
            final Set<String> mappedSelectors = providerRolePrivileges.mappedSelectors(role);
            if (privilege == Privilege.TABLE_READ && providerRolePrivileges.holdsGlobally(role, privilege)
                    && !(everyoneColumns.isSelector() && mappedSelectors.equals(Set.of(everyoneColumns.selector())))) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.OVERRIDES_MAPPED_COLUMNS,
                        "role '" + role + "' already holds " + privilege + " over every table, mapped to the columns "
                                + new TreeSet<>(mappedSelectors) + "; on table '" + definition.getName() + "' the entry's "
                                + "columns replace them, so removing the entry changes what the role reads there"));
            } else if (providerRolePrivileges.holdsGlobally(role, privilege)) {
                report.add(new IneffectiveGrant(role, privilege, IneffectiveReason.ALREADY_GLOBAL,
                        privilege == Privilege.TABLE_READ
                                ? "role '" + role + "' already holds " + privilege + " over every table, so this grant opens "
                                        + "no table to it, and its 'columns' are the role's mapped default; the entry's "
                                        + "'rows' still apply to it on table '" + definition.getName() + "'"
                                : "role '" + role + "' already holds " + privilege + " over every table, so this grant "
                                        + "changes nothing for it"));
            }
        }
        return List.copyOf(report);
    }

    /** Whether {@code wider} admits, on the columns and classification {@code stored}, a column {@code narrower} does not. */
    private static boolean admitsBeyond(ColumnPolicy wider, ColumnPolicy narrower, Map<String, Boolean> stored) {
        return stored.entrySet().stream()
                .anyMatch(column -> wider.admits(column.getKey(), column.getValue()) && !narrower.admits(column.getKey(), column.getValue()));
    }

    private TableDefinitionEntity require(String table) {
        return definitions.findById(table).orElseThrow(() -> new TableNotFoundException("table '" + table + "' not found"));
    }

    private TableDefinitionEntity lock(String table) {
        return definitions.findForUpdate(table).orElseThrow(() -> new TableNotFoundException("table '" + table + "' not found"));
    }

    private static TableNotFoundException noEntry(String table, String role) {
        return new TableNotFoundException("table '" + table + "' has no access entry for role '" + role + "'");
    }
}
