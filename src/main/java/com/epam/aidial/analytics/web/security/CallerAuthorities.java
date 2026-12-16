package com.epam.aidial.analytics.web.security;

import org.springframework.security.core.GrantedAuthority;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The one place a caller's granted authorities are assembled, for all four authentication entry points:
 * Bearer JWT, opaque-token introspection, DIAL API key over HTTP, and DIAL API key over the Flight
 * surface. Every caller carries the same three kinds of authority — its expanded {@link Privilege}s under
 * {@link PrivilegeAuthority#PREFIX}, its <em>raw</em> provider role names under
 * {@link ProviderRoleAuthority#PREFIX}, and, for each raw role its mapping assigns one, that role's default
 * read-column selector under {@link ProviderRoleAuthority#SELECTOR_PREFIX}, paired with the role so a selector is
 * never reconstructed from the flat privilege set.
 *
 * <p>This exists because the Flight API-key path used to omit the raw provider roles while the three HTTP
 * paths added them, and both share one {@code ApiKeyCache} entry keyed by the credential — so whichever
 * surface introspected a key first decided whether per-table grants could match it at all.
 */
public final class CallerAuthorities {

    private CallerAuthorities() {
    }

    /**
     * The authorities for a caller holding {@code privileges}, carrying {@code rawProviderRoles}, whose roles map to
     * {@code selectors}. Any may be empty: a valid credential that maps to no privilege is still authenticated, and may
     * still be authorized for a specific table by a grant naming one of its provider roles.
     */
    public static List<GrantedAuthority> build(Set<Privilege> privileges, Collection<String> rawProviderRoles,
            Map<String, String> selectors) {
        final List<GrantedAuthority> authorities = new ArrayList<>(privileges.size() + rawProviderRoles.size() + selectors.size());
        for (final Privilege privilege : privileges) {
            authorities.add(PrivilegeAuthority.of(privilege));
        }
        for (final String rawRole : rawProviderRoles) {
            authorities.add(ProviderRoleAuthority.of(rawRole));
        }
        selectors.forEach((role, selector) -> authorities.add(ProviderRoleAuthority.selector(role, selector)));
        return authorities;
    }

    /** The same, for an entry point that already holds its raw roles as authorities. */
    public static List<GrantedAuthority> buildFromAuthorities(Set<Privilege> privileges,
            Collection<? extends GrantedAuthority> rawProviderAuthorities, Map<String, String> selectors) {
        return build(privileges, rawProviderAuthorities.stream().map(GrantedAuthority::getAuthority).toList(), selectors);
    }
}
