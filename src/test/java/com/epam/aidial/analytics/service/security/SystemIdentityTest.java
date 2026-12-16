package com.epam.aidial.analytics.service.security;

import com.epam.aidial.analytics.web.security.Privilege;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit coverage for {@link SystemIdentity}.
 *
 * <p>The restoration cases matter more than the elevation one. Spring's scheduler pool is shared with the
 * blob poller and the data-sync job, and the security context is thread-local — a leaked elevated context
 * would silently grant whatever ran next on that thread the ability to read sensitive columns, with nothing
 * to indicate it had happened.
 */
class SystemIdentityTest {

    private final SystemIdentity systemIdentity = new SystemIdentity();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static Authentication caller() {
        return new UsernamePasswordAuthenticationToken(
                "someone@example.com", null, List.of(new SimpleGrantedAuthority("PRIVILEGE_TABLE_READ")));
    }

    @Test
    void workRunsAsSystemPrincipalHoldingExactlyTwoReadPrivileges() {
        final var seen = new java.util.concurrent.atomic.AtomicReference<Authentication>();

        systemIdentity.runAsSystem(() -> seen.set(SecurityContextHolder.getContext().getAuthentication()));

        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().getName()).isEqualTo(SystemIdentity.SYSTEM_PRINCIPAL);
        // Exactly what a scheduled refresh needs, and nothing more: the read, and the get its row-policy translation
        // resolves at, held explicitly since neither implies the other. It carries no provider role, so no read-column
        // policy narrows it: it reads every column, a sensitive one included.
        assertThat(seen.get().getAuthorities())
                .extracting(Object::toString)
                .containsExactlyInAnyOrder("PRIVILEGE_TABLE_READ", "PRIVILEGE_TABLE_GET");
    }

    @Test
    void theSystemPrincipalDoesNotCarryTheWildcardEveryCallerDoes() {
        final SecurityClaimsExtractor claims = new SecurityClaimsExtractor();
        final var asSystem = new java.util.concurrent.atomic.AtomicReference<java.util.Set<String>>();

        systemIdentity.runAsSystem(() -> asSystem.set(claims.getProviderRoles()));
        SecurityContextHolder.getContext().setAuthentication(caller());

        // A policy stored for everyone must never confine background work.
        assertThat(asSystem.get()).isEmpty();
        assertThat(claims.getProviderRoles()).containsExactly(SecurityClaimsExtractor.ANYONE);
    }

    @Test
    void theSystemPrincipalHoldsNoAdministrativePrivilege() {
        final var seen = new java.util.concurrent.atomic.AtomicReference<Authentication>();

        systemIdentity.runAsSystem(() -> seen.set(SecurityContextHolder.getContext().getAuthentication()));

        assertThat(SystemIdentity.SYSTEM_PRIVILEGES)
                .doesNotContain(Privilege.TABLE_GRANT, Privilege.TABLE_CREATE,
                        Privilege.TABLE_DELETE, Privilege.REGISTRY_ADMIN);
        assertThat(seen.get().getAuthorities()).hasSize(SystemIdentity.SYSTEM_PRIVILEGES.size());
    }

    @Test
    void emptyContextIsRestoredAfterwards() {
        systemIdentity.runAsSystem(() -> { });

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void callersContextIsRestoredAfterwards() {
        final SecurityContext original = SecurityContextHolder.createEmptyContext();
        original.setAuthentication(caller());
        SecurityContextHolder.setContext(original);

        systemIdentity.runAsSystem(() -> { });

        assertThat(SecurityContextHolder.getContext()).isSameAs(original);
        assertThat(SecurityContextHolder.getContext().getAuthentication().getName())
                .isEqualTo("someone@example.com");
    }

    @Test
    void contextIsRestoredEvenWhenTheWorkThrows() {
        final SecurityContext original = SecurityContextHolder.createEmptyContext();
        original.setAuthentication(caller());
        SecurityContextHolder.setContext(original);

        // The failure path is the one that matters: a refresh that throws must not leave the thread elevated
        // for the blob poller or data-sync job that shares it.
        assertThatThrownBy(() -> systemIdentity.runAsSystem(() -> {
            throw new IllegalStateException("refresh blew up");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(SecurityContextHolder.getContext()).isSameAs(original);
    }

    @Test
    void elevatedContextDoesNotLeakIntoCallersOwnContextObject() {
        final SecurityContext original = SecurityContextHolder.createEmptyContext();
        original.setAuthentication(caller());
        SecurityContextHolder.setContext(original);

        systemIdentity.runAsSystem(() -> { });

        // The elevation uses a fresh context rather than mutating the caller's, so the caller's object is
        // untouched even if something else still holds a reference to it.
        assertThat(original.getAuthentication().getName()).isEqualTo("someone@example.com");
    }
}
