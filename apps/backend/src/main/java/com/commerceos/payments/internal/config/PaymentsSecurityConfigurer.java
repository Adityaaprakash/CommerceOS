package com.commerceos.payments.internal.config;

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
 * Registers fail-closed Spring Security authorization rules for checkout payment initiation,
 * storefront verification, merchant payment integration endpoints, and the narrow CSRF-exempt
 * Razorpay callback route pinned to verified tenant storefront origins.
 */
@Configuration(proxyBeanMethods = false)
public class PaymentsSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution paymentsHttpSecurityContribution(
            TrustedTenantContextPort trustedTenantContextPort,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        PaymentCallbackTenantResolutionFilter callbackFilter =
                new PaymentCallbackTenantResolutionFilter(trustedTenantContextPort, exceptionResolver);
        return http -> http.addFilterBefore(callbackFilter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.GET, "/api/v1/track/orders/*/payments")
                        .permitAll()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/checkout/orders/*/payment-attempts",
                                "/api/v1/payments/verify",
                                "/api/v1/payments/callback/*",
                                "/api/v1/webhooks/commerce-payments/*")
                        .permitAll()
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/v1/merchant/payments/orders/*",
                                "/api/v1/merchant/refunds",
                                "/api/v1/merchant/refunds/*",
                                "/api/v1/merchant/orders/*/refunds",
                                "/api/v1/merchant/orders/*/cod-collection",
                                "/api/v1/merchant/cod-collections")
                        .hasRole("MERCHANT")
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/merchant/orders/*/refunds",
                                "/api/v1/merchant/refunds/*/execute",
                                "/api/v1/merchant/refunds/*/credit-notes",
                                "/api/v1/merchant/orders/*/cod-collect",
                                "/api/v1/merchant/orders/*/cod-reconcile")
                        .hasRole("MERCHANT")
                        .requestMatchers(
                                "/api/v1/merchant/integrations/payments", "/api/v1/merchant/integrations/payments/**")
                        .hasRole("MERCHANT"));
    }

    static final class PaymentCallbackTenantResolutionFilter extends OncePerRequestFilter {

        private static final String HEADER_X_TENANT_ID = "X-Tenant-Id";

        private final TrustedTenantContextPort trustedTenantContextPort;
        private final HandlerExceptionResolver exceptionResolver;

        PaymentCallbackTenantResolutionFilter(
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
            return !path.startsWith("/api/v1/payments/callback/");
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
                            "Payment callback requests must not supply client X-Tenant-Id headers.");
                }
                ResolvedTenantContext resolved = trustedTenantContextPort
                        .resolveTrustedStorefrontTenant(request)
                        .orElseThrow(() -> CommerceOsException.of(
                                ApiErrorCode.TENANCY_NOT_RESOLVED,
                                "Payment callback tenant context could not be verified."));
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
