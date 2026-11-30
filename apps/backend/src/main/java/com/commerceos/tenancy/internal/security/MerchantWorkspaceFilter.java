package com.commerceos.tenancy.internal.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.AuthenticatedActor;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import com.commerceos.tenancy.application.MembershipModels.AuthorizedMerchantWorkspace;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Resolves and validates explicit {@code X-Tenant-Id} workspace context for {@code /api/v1/merchant/**},
 * revalidating active DB membership, tenant lifecycle, and mandatory MFA on every request while
 * keeping {@code POST /api/v1/merchant/staff/invitations/accept} free of pre-existing membership checks.
 */
public class MerchantWorkspaceFilter extends OncePerRequestFilter {

    public static final String HEADER_TENANT_ID = "X-Tenant-Id";
    public static final String AUTHORIZED_WORKSPACE_ATTR =
            MerchantWorkspaceFilter.class.getName() + ".AUTHORIZED_WORKSPACE";
    public static final String OPTIONAL_INVITE_TENANT_ID_ATTR =
            MerchantWorkspaceFilter.class.getName() + ".OPTIONAL_INVITE_TENANT_ID";

    private static final String INVITATION_ACCEPT_PATH = "/api/v1/merchant/staff/invitations/accept";

    private final MerchantAuthorizationGuard authorizationGuard;
    private final HandlerExceptionResolver exceptionResolver;

    public MerchantWorkspaceFilter(
            MerchantAuthorizationGuard authorizationGuard, HandlerExceptionResolver exceptionResolver) {
        this.authorizationGuard = Objects.requireNonNull(authorizationGuard, "authorizationGuard must not be null");
        this.exceptionResolver = Objects.requireNonNull(exceptionResolver, "exceptionResolver must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        return !path.startsWith("/api/v1/merchant/") && !"/api/v1/merchant".equals(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            if (isInvitationAcceptRequest(request)) {
                parseOptionalTenantHeader(request)
                        .ifPresent(tenantId -> request.setAttribute(OPTIONAL_INVITE_TENANT_ID_ATTR, tenantId));
                filterChain.doFilter(request, response);
                return;
            }

            UUID tenantId = parseRequiredTenantHeader(request);
            AuthenticatedActor actor = extractActor();
            AuthorizedMerchantWorkspace workspace = authorizationGuard.authorizeWorkspaceAccess(actor, tenantId);
            request.setAttribute(AUTHORIZED_WORKSPACE_ATTR, workspace);

            try (TenantContextHolder.Scope ignored = TenantContextHolder.open(TenantContext.ofId(tenantId))) {
                filterChain.doFilter(request, response);
            }
        } catch (CommerceOsException ex) {
            SecurityContextHolder.clearContext();
            exceptionResolver.resolveException(request, response, null, ex);
        }
    }

    private static boolean isInvitationAcceptRequest(HttpServletRequest request) {
        return "POST".equalsIgnoreCase(request.getMethod()) && INVITATION_ACCEPT_PATH.equals(request.getRequestURI());
    }

    private static AuthenticatedActor extractActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedActor actor) {
            return actor;
        }
        throw CommerceOsException.of(ApiErrorCode.AUTHENTICATION_REQUIRED, "Authentication is required.");
    }

    private static Optional<UUID> parseOptionalTenantHeader(HttpServletRequest request) {
        List<String> values = collectHeaderValues(request);
        if (values.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(parseSingleUuid(values));
    }

    private static UUID parseRequiredTenantHeader(HttpServletRequest request) {
        List<String> values = collectHeaderValues(request);
        if (values.isEmpty()) {
            throw CommerceOsException.of(
                    ApiErrorCode.TENANT_SELECTION_REQUIRED, "X-Tenant-Id workspace header is required.");
        }
        return parseSingleUuid(values);
    }

    private static List<String> collectHeaderValues(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders(HEADER_TENANT_ID);
        List<String> values = new ArrayList<>();
        if (headers != null) {
            while (headers.hasMoreElements()) {
                String value = headers.nextElement();
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static UUID parseSingleUuid(List<String> values) {
        if (values.size() != 1) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION,
                    "X-Tenant-Id header must contain exactly one workspace UUID.");
        }
        String raw = values.get(0).trim();
        if (raw.isEmpty() || raw.contains(",")) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION,
                    "X-Tenant-Id header must contain a single valid workspace UUID.");
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw CommerceOsException.of(
                    ApiErrorCode.INVALID_TENANT_SELECTION, "X-Tenant-Id header is not a valid UUID.");
        }
    }
}
