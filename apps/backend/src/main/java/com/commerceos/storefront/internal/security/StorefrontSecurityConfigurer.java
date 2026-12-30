package com.commerceos.storefront.internal.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.ResolvedTenantContext;
import com.commerceos.shared.security.SecurityChainContribution;
import com.commerceos.shared.security.TrustedTenantContextPort;
import com.commerceos.shared.tenancy.TenantContext;
import com.commerceos.shared.tenancy.TenantContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Registers fail-closed tenant host resolution and explicit read-only {@code GET} permits for
 * {@code /api/v1/storefront/**}. Never accepts client {@code X-Tenant-Id} spoofing.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class StorefrontSecurityConfigurer {

    @Bean
    SecurityChainContribution storefrontSecurityContribution(
            TrustedTenantContextPort trustedTenantContextPort,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        StorefrontTenantResolutionFilter filter =
                new StorefrontTenantResolutionFilter(trustedTenantContextPort, exceptionResolver);
        return http -> http.addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                HttpMethod.GET,
                                "/api/v1/storefront/config",
                                "/api/v1/storefront/serviceability",
                                "/api/v1/storefront/pages/{slug}",
                                "/api/v1/storefront/products",
                                "/api/v1/storefront/products/{slug}",
                                "/api/v1/storefront/collections",
                                "/api/v1/storefront/collections/{slug}",
                                "/api/v1/storefront/search/suggestions",
                                "/api/v1/storefront/media/{mediaId}")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/storefront/products/{slug}/configuration/preview")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/storefront-preview/resolve")
                        .permitAll()
                        .requestMatchers("/api/v1/merchant/storefront/**")
                        .hasRole("MERCHANT"));
    }

    static final class StorefrontTenantResolutionFilter extends OncePerRequestFilter {

        private static final String HEADER_X_TENANT_ID = "X-Tenant-Id";

        private final TrustedTenantContextPort trustedTenantContextPort;
        private final HandlerExceptionResolver exceptionResolver;

        StorefrontTenantResolutionFilter(
                TrustedTenantContextPort trustedTenantContextPort, HandlerExceptionResolver exceptionResolver) {
            this.trustedTenantContextPort =
                    Objects.requireNonNull(trustedTenantContextPort, "trustedTenantContextPort must not be null");
            this.exceptionResolver = Objects.requireNonNull(exceptionResolver, "exceptionResolver must not be null");
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            if (path == null || "OPTIONS".equalsIgnoreCase(request.getMethod())) {
                return true;
            }
            return !path.startsWith("/api/v1/storefront/");
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                throws ServletException, IOException {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
            response.setHeader(HttpHeaders.PRAGMA, "no-cache");

            try {
                if (request.getHeader(HEADER_X_TENANT_ID) != null) {
                    throw CommerceOsException.of(
                            ApiErrorCode.TENANCY_NOT_RESOLVED,
                            "Storefront requests must not supply client X-Tenant-Id headers.");
                }
                ResolvedTenantContext resolved = trustedTenantContextPort
                        .resolveTrustedStorefrontTenant(request)
                        .orElseThrow(() -> CommerceOsException.of(
                                ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront tenant context could not be resolved."));
                if (!resolved.storefrontPublished()) {
                    throw CommerceOsException.of(ApiErrorCode.TENANCY_NOT_RESOLVED, "Storefront is not published.");
                }
                TenantContext tenantContext = new TenantContext(
                        resolved.tenantId(), null, resolved.canonicalOrigin(), resolved.storefrontPublished());
                try (TenantContextHolder.Scope ignored = TenantContextHolder.open(tenantContext)) {
                    filterChain.doFilter(request, response);
                }
            } catch (CommerceOsException ex) {
                exceptionResolver.resolveException(request, response, null, ex);
            }
        }
    }
}
