package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.domain.IdentityPoolModels.SessionRecord;
import com.commerceos.identity.internal.security.AudienceResolver.ResolvedRequestBoundary;
import com.commerceos.shared.audit.AuditResult;
import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthAudience;
import com.commerceos.shared.security.AuthSessionState;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Enforces audience isolation, trusted origin checks, PostgreSQL-backed session authentication,
 * CSRF synchronizer token checks, and {@code no-store} cache headers on {@code /api/v1/auth/**}.
 */
public class IdentityAuthFilter extends OncePerRequestFilter {

    public static final String REQUEST_BOUNDARY_ATTR = IdentityAuthFilter.class.getName() + ".BOUNDARY";

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final AudienceResolver audienceResolver;
    private final SessionCookieCodec cookieCodec;
    private final SessionService sessionService;
    private final CsrfTokenService csrfTokenService;
    private final IdentityAuditHelper auditHelper;
    private final HandlerExceptionResolver exceptionResolver;

    public IdentityAuthFilter(
            AudienceResolver audienceResolver,
            SessionCookieCodec cookieCodec,
            SessionService sessionService,
            CsrfTokenService csrfTokenService,
            IdentityAuditHelper auditHelper,
            HandlerExceptionResolver exceptionResolver) {
        this.audienceResolver = Objects.requireNonNull(audienceResolver, "audienceResolver must not be null");
        this.cookieCodec = Objects.requireNonNull(cookieCodec, "cookieCodec must not be null");
        this.sessionService = Objects.requireNonNull(sessionService, "sessionService must not be null");
        this.csrfTokenService = Objects.requireNonNull(csrfTokenService, "csrfTokenService must not be null");
        this.auditHelper = Objects.requireNonNull(auditHelper, "auditHelper must not be null");
        this.exceptionResolver = Objects.requireNonNull(exceptionResolver, "exceptionResolver must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path == null
                || (!path.startsWith("/api/v1/auth")
                        && !path.startsWith("/api/v1/account")
                        && !path.startsWith("/api/v1/merchant")
                        && !path.startsWith("/api/v1/platform")
                        && !isCartPath(path)
                        && !isCheckoutPath(path)
                        && !isTrackPath(path)
                        && !isPaymentsVerifyPath(path));
    }

    private static boolean isCartPath(String path) {
        return "/api/v1/cart".equals(path) || path.startsWith("/api/v1/cart/");
    }

    private static boolean isCheckoutPath(String path) {
        return "/api/v1/checkout".equals(path) || path.startsWith("/api/v1/checkout/");
    }

    private static boolean isTrackPath(String path) {
        return "/api/v1/track".equals(path) || path.startsWith("/api/v1/track/");
    }

    private static boolean isPaymentsVerifyPath(String path) {
        return "/api/v1/payments/verify".equals(path);
    }

    private static boolean isSelfServiceSignupPath(String path) {
        return "/api/v1/platform/signup".equals(path) || path.startsWith("/api/v1/platform/signup/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
        response.setHeader(HttpHeaders.PRAGMA, "no-cache");

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        try {
            boolean safeRead = SAFE_METHODS.contains(request.getMethod().toUpperCase(java.util.Locale.ROOT));
            ResolvedRequestBoundary boundary = safeRead
                    ? audienceResolver.resolveForSafeRead(request)
                    : audienceResolver.resolveForMutation(request);
            request.setAttribute(REQUEST_BOUNDARY_ATTR, boundary);

            AuthAudience requiredAudience = expectedPathAudience(request.getRequestURI());
            if (requiredAudience != null && boundary.audience() != requiredAudience) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUDIENCE_MISMATCH, "Origin audience is not permitted for this endpoint.");
            }
            ResolvedTenantContext tenantCtx = resolveAndValidateTenantContext(requiredAudience, boundary, request);
            if (tenantCtx != null && (requiredAudience == null || requiredAudience == AuthAudience.SHOPPER)) {
                TenantContextHolder.Scope scope = TenantContextHolder.open(new TenantContext(
                        tenantCtx.tenantId(), null, tenantCtx.canonicalOrigin(), tenantCtx.storefrontPublished()));
                try {
                    executeAuthenticatedChain(request, response, filterChain, boundary, safeRead);
                } finally {
                    scope.close();
                }
            } else {
                executeAuthenticatedChain(request, response, filterChain, boundary, safeRead);
            }
        } catch (CommerceOsException ex) {
            SecurityContextHolder.clearContext();
            auditRejectedRequestIfNeeded(request, ex);
            exceptionResolver.resolveException(request, response, null, ex);
        }
    }

    private static ResolvedTenantContext resolveAndValidateTenantContext(
            AuthAudience requiredAudience, ResolvedRequestBoundary boundary, HttpServletRequest request) {
        ResolvedTenantContext tenantCtx = boundary.tenantContext();
        if (requiredAudience != AuthAudience.SHOPPER) {
            return tenantCtx;
        }
        if (request.getHeader("X-Tenant-Id") != null) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED,
                    "Shopper account requests must not supply client X-Tenant-Id headers.");
        }
        if (tenantCtx == null || !tenantCtx.storefrontPublished()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANCY_NOT_RESOLVED, "Published storefront tenant context is required.");
        }
        return tenantCtx;
    }

    private void executeAuthenticatedChain(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            ResolvedRequestBoundary boundary,
            boolean safeRead)
            throws ServletException, IOException {
        AuthenticatedActor actor = authenticateCookieIfPresent(request, boundary);
        String path = request.getRequestURI();
        if (actor == null && requiresAuthenticatedSession(path)) {
            throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
        }
        if (actor != null && path != null && path.startsWith("/api/v1/platform") && !isSelfServiceSignupPath(path)) {
            assertCompletedPlatformMfa(actor);
        }
        if (!safeRead) {
            validateCsrf(request, boundary.audience(), actor);
        }
        if (actor != null) {
            UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                    actor,
                    null,
                    List.of(
                            new SimpleGrantedAuthority(
                                    "ROLE_" + actor.audience().name()),
                            new SimpleGrantedAuthority(
                                    "STATE_" + actor.authState().name())));
            SecurityContextHolder.getContext().setAuthentication(auth);
        }
        filterChain.doFilter(request, response);
    }

    private static void assertCompletedPlatformMfa(AuthenticatedActor actor) {
        if (actor.authState() == AuthSessionState.MFA_CHALLENGE) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_VERIFICATION_REQUIRED, "Complete MFA verification before accessing platform.");
        }
        if (actor.authState() == AuthSessionState.MFA_ENROLL_REQUIRED || !actor.mfaEnabled()) {
            throw CommerceOsException.of(
                    ApiErrorCode.MFA_ENROLL_REQUIRED, "MFA enrollment is required before accessing platform.");
        }
    }

    private static AuthAudience expectedPathAudience(String path) {
        if (path == null) {
            return null;
        }
        if (path.startsWith("/api/v1/account")
                || isCartPath(path)
                || isCheckoutPath(path)
                || isTrackPath(path)
                || isPaymentsVerifyPath(path)) {
            return AuthAudience.SHOPPER;
        }
        if (path.startsWith("/api/v1/merchant")
                || "/api/v1/auth/workspaces".equals(path)
                || isSelfServiceSignupPath(path)) {
            return AuthAudience.MERCHANT;
        }
        if (path.startsWith("/api/v1/platform")) {
            return AuthAudience.PLATFORM;
        }
        return null;
    }

    private AuthenticatedActor authenticateCookieIfPresent(
            HttpServletRequest request, ResolvedRequestBoundary boundary) {
        Optional<String> rawToken = cookieCodec.readSessionToken(request, boundary.audience());
        if (rawToken.isEmpty()) {
            return null;
        }
        java.util.UUID tenantId =
                boundary.tenantContext() != null ? boundary.tenantContext().tenantId() : null;
        Optional<SessionRecord> resolved =
                sessionService.resolveValidSession(boundary.audience(), tenantId, rawToken.get());
        if (resolved.isEmpty()) {
            return null;
        }
        SessionRecord session = resolved.get();
        return new AuthenticatedActor(
                session.userId(),
                session.audience(),
                session.authState(),
                session.tenantId(),
                session.id(),
                session.mfaVerifiedAt(),
                session.mfaEnabled());
    }

    private void validateCsrf(HttpServletRequest request, AuthAudience audience, AuthenticatedActor actor) {
        String headerToken = request.getHeader(CsrfTokenService.CSRF_HEADER_NAME);
        if (actor != null) {
            if (!csrfTokenService.verifyForSession(actor, headerToken)) {
                throw CommerceOsException.of(ApiErrorCode.CSRF_INVALID, "Invalid or missing CSRF token.");
            }
            return;
        }
        String preAuthBinding =
                cookieCodec.readPreAuthCsrfBinding(request, audience).orElse(null);
        if (!csrfTokenService.verifyForPreAuth(audience, preAuthBinding, headerToken)) {
            throw CommerceOsException.of(ApiErrorCode.CSRF_INVALID, "Invalid or missing pre-auth CSRF token.");
        }
    }

    private static boolean requiresAuthenticatedSession(String path) {
        if (path == null || isSelfServiceSignupPath(path)) {
            return false;
        }
        return "/api/v1/auth/logout".equals(path)
                || "/api/v1/auth/workspaces".equals(path)
                || path.startsWith("/api/v1/auth/mfa/")
                || path.startsWith("/api/v1/account")
                || path.startsWith("/api/v1/merchant")
                || path.startsWith("/api/v1/platform");
    }

    private void auditRejectedRequestIfNeeded(HttpServletRequest request, CommerceOsException ex) {
        ApiErrorCode code = ex.errorCode();
        if (code != ApiErrorCode.CSRF_INVALID
                && code != ApiErrorCode.ORIGIN_REJECTED
                && code != ApiErrorCode.AUDIENCE_MISMATCH) {
            return;
        }
        ResolvedRequestBoundary boundary = (ResolvedRequestBoundary) request.getAttribute(REQUEST_BOUNDARY_ATTR);
        AuthAudience audience = boundary != null ? boundary.audience() : null;
        java.util.UUID tenantId = (boundary != null && boundary.tenantContext() != null)
                ? boundary.tenantContext().tenantId()
                : null;
        auditHelper.recordIndependentFailure(
                audience,
                tenantId,
                null,
                "AUTH_BOUNDARY_REJECTED",
                request.getRequestURI(),
                AuditResult.DENIED,
                Map.of("errorCode", code.name()));
    }
}
