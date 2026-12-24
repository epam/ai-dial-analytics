package com.epam.aidial.analytics.web.security;

import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;

import java.util.EnumSet;
import java.util.Set;

/**
 * A reserved name accepted in any {@code roles-mapping} that expands to a set of {@link Privilege}s.
 *
 * <p>A bundle exists only in configuration: it is expanded once when the mapping is parsed and is
 * invisible below that point — no endpoint, filter or evaluator branches on a bundle name. That is what
 * removes the {@code FULL_ADMIN} short-circuit the per-table evaluator used to carry: a caller holding
 * every privilege is authorized because it holds the privilege, not because of its role name.
 *
 * <p>Each bundle stores its privileges <b>minimally</b> and is closed by {@link PrivilegeImplications} at
 * expansion time, so implication has one source of truth. {@code FULL_ADMIN} and {@code READ_ONLY_ADMIN}
 * expand to exactly the authority the corresponding application role carried before privileges existed,
 * with two deliberate exceptions, declared in the {@code authentication} capability.
 * {@code GET /v1/tables/{name}/access} and {@code .../access?role={role}} require {@code TABLE_GRANT}, which
 * {@code READ_ONLY_ADMIN} does not hold, because access entries disclose which provider roles exist and what each may
 * do. And
 * {@code FULL_ADMIN} no longer sees other users' {@code personal} saved queries anywhere, the revision
 * endpoint and the activity feed included, and never sees their {@code private} dashboards. No endpoint widens:
 * {@code REGISTRY_READ} reproduces the reach the old {@code /v1/**} role rule gave pipeline reads rather
 * than extending it.
 *
 * <p>The three bundles that keep personal saved queries declare {@code SAVED_QUERY_WRITE} alone, because
 * it implies {@code SAVED_QUERY_READ}; they confer exactly what they did when they declared both. The
 * saved-query edges do widen one thing outside the bundles: a {@code roles-mapping} that names
 * {@code SAVED_QUERY_WRITE} or {@code SAVED_QUERY_PUBLISH} without {@code SAVED_QUERY_READ} now confers
 * the read as well.
 *
 * <p>Every bundle reads the instance settings ({@code SETTINGS_READ}); only {@code FULL_ADMIN}, holding every
 * privilege, replaces them.
 *
 * <p>Each bundle also carries a default read-column selector, kept with the provider role it is mapped to and never
 * granted as an authority: {@code all} for the full administrator and the sensitive analyst, {@code non_sensitive}
 * for the other two. Analysts hold no {@code TABLE_GET}: a query consumer does not reach table definitions.
 *
 * <p>Bundle names are not valid roles of a table's access entries, which name raw provider roles.
 */
public enum RoleBundle {

    /** Every privilege. The pre-privilege {@code FULL_ADMIN} application role. */
    FULL_ADMIN(EnumSet.allOf(Privilege.class), ColumnPolicy.ALL),

    /** Read every definition and every table's non-sensitive values, plus keep personal saved queries. */
    READ_ONLY_ADMIN(EnumSet.of(
            Privilege.TABLE_GET,
            Privilege.TABLE_READ,
            Privilege.REGISTRY_READ,
            Privilege.AUDIT_READ,
            Privilege.SAVED_QUERY_WRITE,
            Privilege.SETTINGS_READ), ColumnPolicy.NON_SENSITIVE),

    /** An analyst: query every table's non-sensitive values and keep personal saved queries. */
    READ_ONLY_ANALYTIC(EnumSet.of(
            Privilege.TABLE_READ,
            Privilege.SAVED_QUERY_WRITE,
            Privilege.SETTINGS_READ), ColumnPolicy.NON_SENSITIVE),

    /**
     * An analyst reading sensitive values too: no catalog DDL, no grant management, no registry authoring.
     */
    READ_ONLY_SENSITIVE_ANALYTIC(EnumSet.of(
            Privilege.TABLE_READ,
            Privilege.SAVED_QUERY_WRITE,
            Privilege.SETTINGS_READ), ColumnPolicy.ALL);

    private final Set<Privilege> declared;

    private final String selector;

    RoleBundle(Set<Privilege> declared, String selector) {
        this.declared = Set.copyOf(declared);
        this.selector = selector;
    }

    /** The default read-column selector a role mapped to this bundle carries. */
    public String selector() {
        return selector;
    }

    /** The privileges as declared, before implication. Exposed so a test can assert the closure. */
    public Set<Privilege> declaredPrivileges() {
        return declared;
    }

    /** The privileges this bundle confers: the declared set closed under implication. */
    public Set<Privilege> privileges() {
        return PrivilegeImplications.closure(declared);
    }

    /** The bundle with this name, or {@code null} when the name is not a bundle. */
    public static RoleBundle byName(String name) {
        for (final RoleBundle bundle : values()) {
            if (bundle.name().equals(name)) {
                return bundle;
            }
        }
        return null;
    }
}
