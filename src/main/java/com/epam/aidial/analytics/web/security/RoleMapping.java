package com.epam.aidial.analytics.web.security;

import java.util.Set;

/**
 * What one provider role's {@code roles-mapping} entry confers: its privileges, closed under implication, and its
 * default read-column selector ({@code all} or {@code non_sensitive}), or {@code null} when the entry confers no
 * {@code TABLE_READ}. The
 * selector grants nothing by itself; it is the role's read-column policy wherever the role governs a read and its
 * entry on the table states no {@code columns}.
 */
public record RoleMapping(Set<Privilege> privileges, String selector) {

    /** A role mapped to nothing. */
    public static final RoleMapping NONE = new RoleMapping(Set.of(), null);
}
