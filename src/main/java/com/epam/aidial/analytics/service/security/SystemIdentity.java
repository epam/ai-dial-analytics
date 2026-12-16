package com.epam.aidial.analytics.service.security;

import com.epam.aidial.analytics.web.security.CallerAuthorities;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.PrivilegeImplications;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs ADAS's own background work under an authenticated system principal holding <b>exactly two</b>
 * privileges: {@link Privilege#TABLE_READ} and {@link Privilege#TABLE_GET}, globally, and reading {@code all}
 * columns: it carries no provider role, so no read-column policy governs it.
 *
 * <p>Column-level governance is decided from the <em>calling</em> identity
 * ({@link SensitiveColumnAccess} over {@link SecurityClaimsExtractor}), which is the right rule for a
 * request but has no answer on a scheduler thread: there is no caller, so in {@code oidc} mode the thread
 * reads as unauthenticated and every table is hidden from it. A pipeline registered over such a
 * column would then validate, preview and refresh on demand, yet fail on every single tick —
 * permanently, and only in a secured deployment. Giving the schedule an identity of its own is what makes
 * scheduled execution behave like the on-demand execution it is supposed to automate.
 *
 * <p>Those two privileges are the <b>whole</b> of what a scheduled refresh needs, and naming them is what
 * bounds the elevation. Before privileges existed, the narrowest thing that could be granted was
 * {@code FULL_ADMIN} — catalog DDL, grant management, registry authoring and backfill included — which had
 * to be justified in prose rather than by construction. It now cannot administer anything: an operation
 * requiring {@link Privilege#TABLE_GRANT}, {@link Privilege#TABLE_CREATE}, {@link Privilege#TABLE_DELETE}
 * or {@link Privilege#REGISTRY_ADMIN} is denied under this principal.
 *
 * <p>A refresh <em>writes</em> its target table, and it does so through the service layer rather than
 * through the gated {@code POST /v1/tables/{name}/rows}, so no {@link Privilege#TABLE_WRITE} check is on
 * its path today. If service-layer writes are ever brought under that privilege, this principal must be
 * extended to hold it.
 *
 * <p>The laundering risk that follows from the read elevation (a protected input column aggregated into
 * an unprotected target column) is closed at declaration time instead: the aggregate validator requires a
 * target column derived from a sensitive input column to be declared sensitive itself — <em>including</em>
 * a column the declaration reaches through the input's enrichment grain join, which it resolves through
 * the same flat entity view and governs identically. That totality is the justification for the
 * elevation, so a field the pipeline surface can read and that rule does not cover would invalidate it.
 *
 * <p><b>The context is always restored.</b> Spring's scheduler thread pool is shared with the blob poller
 * and the data-sync job, and {@link SecurityContextHolder}'s default strategy is thread-local — a leaked
 * elevated context would silently elevate whatever ran next on the same thread. The previous context is
 * therefore captured and put back in a {@code finally}, including on the exceptional path.
 */
@Slf4j
@Component
public class SystemIdentity {

    /** The principal name background work runs as; appears in nothing user-facing, only in traces/logs. */
    static final String SYSTEM_PRINCIPAL = "adas-system";

    /**
     * Exactly what background work requires, and nothing more — closed under the implication DAG, like every
     * other held privilege set. {@code TABLE_READ} implies no {@code TABLE_GET}, so both are named: a scheduled
     * refresh reads its input at {@code TABLE_READ}, and a row policy's {@code where} is translated against the
     * catalog at {@code TABLE_GET}.
     */
    static final Set<Privilege> SYSTEM_PRIVILEGES = PrivilegeImplications.closure(
            EnumSet.of(Privilege.TABLE_READ, Privilege.TABLE_GET));

    private static final Authentication SYSTEM = new UsernamePasswordAuthenticationToken(
            SYSTEM_PRINCIPAL, null, CallerAuthorities.build(SYSTEM_PRIVILEGES, List.of(), Map.of()));

    /** Whether {@code authentication} is the system principal itself, not a caller that happens to share its name. */
    static boolean isSystem(Authentication authentication) {
        return authentication == SYSTEM;
    }

    /** Runs {@code work} as the system principal, restoring the caller's context afterwards. */
    public void runAsSystem(Runnable work) {
        final SecurityContext previous = SecurityContextHolder.getContext();
        final SecurityContext elevated = SecurityContextHolder.createEmptyContext();
        elevated.setAuthentication(SYSTEM);
        SecurityContextHolder.setContext(elevated);
        try {
            work.run();
        } finally {
            // Restore rather than clear: this thread may be servicing something that had its own context.
            SecurityContextHolder.setContext(previous);
        }
    }
}
