package com.epam.aidial.analytics.web.security;

import lombok.AccessLevel;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.ClaimAccessor;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Extracts provider role names from a claim set, reading each configured dotted claim path (e.g.
 * {@code roles} or {@code resource_access.roles}). A path may resolve to a single string or a list of
 * strings; both forms are collected. The raw role names are returned as authorities (with an optional
 * prefix) for later mapping onto {@link com.epam.aidial.analytics.web.security.Privilege}s. Works over
 * any {@link ClaimAccessor}, so the same
 * extraction serves both verified JWTs and opaque-token introspection attributes.
 *
 * <p>A path that does not resolve is logged at WARN the first time, once per path and converter (so once per
 * provider), and at DEBUG after that. A token without a configured path is normal, so a per-request WARN would be
 * noise; a path that never resolves, such as a typo, still names itself once at the default log level.
 *
 * @param <T> the claim source (a {@code Jwt} for the JWT path, or the userinfo attributes for opaque)
 */
@Data
@Slf4j
public class MultiPathGrantedAuthoritiesConverter<T extends ClaimAccessor>
        implements Converter<T, Collection<GrantedAuthority>> {

    private static final String DEFAULT_AUTHORITY_PREFIX = "SCOPE_";
    private String authorityPrefix = DEFAULT_AUTHORITY_PREFIX;

    private List<String> authoritiesPaths;

    @Getter(AccessLevel.NONE)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private final Set<String> unresolvedPathsReported = ConcurrentHashMap.newKeySet();

    @Override
    public List<GrantedAuthority> convert(T token) {
        var authorities = getAuthorities(token);
        return authorities.stream()
                .map(authority -> (GrantedAuthority) new SimpleGrantedAuthority(authorityPrefix + authority))
                .collect(Collectors.toList());
    }

    private Set<String> getAuthorities(T token) {
        Set<String> authorities = new HashSet<>();
        final Map<String, Object> claims = token.getClaims();
        authoritiesPaths.stream()
                .map(path -> extractPath(path, claims))
                .filter(Objects::nonNull)
                .forEach(c -> extractRoles(c, authorities));
        return authorities;
    }

    private Object extractPath(String path, Map<String, Object> claims) {
        Object current = claims;
        for (String partPath : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                reportUnresolved(path, "failed at '" + partPath + "'");
                return null;
            }
            current = map.get(partPath);
        }

        if (current == null) {
            reportUnresolved(path, "extract as null");
        }
        return current;
    }

    private void reportUnresolved(String path, String detail) {
        if (unresolvedPathsReported.add(path)) {
            log.warn("Authority path '{}' {}; reported once per path, check the configured claim path if no token carries it",
                    path, detail);
        } else {
            log.debug("Authority path '{}' {}", path, detail);
        }
    }

    private void extractRoles(Object value, Set<String> authorities) {
        if (value instanceof String role) {
            authorities.add(role);
        } else if (value instanceof Collection<?> listRoles) {
            for (Object role : listRoles) {
                if (role instanceof String roleString) {
                    authorities.add(roleString);
                } else {
                    log.warn("Unsupported authority value type: {}", role.getClass());
                }
            }
        }
    }
}
