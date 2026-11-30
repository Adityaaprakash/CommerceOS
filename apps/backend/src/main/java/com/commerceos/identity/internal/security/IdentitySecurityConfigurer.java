package com.commerceos.identity.internal.security;

import com.commerceos.identity.internal.audit.IdentityAuditHelper;
import com.commerceos.identity.internal.config.AuthProperties;
import com.commerceos.identity.internal.config.AuthStartupValidator;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.SecurityChainContribution;
import com.commerceos.shared.security.TrustedTenantContextPort;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Registers audience-aware authentication, CSRF, CORS, and endpoint authorization rules for
 * {@code /api/v1/auth/**} into the shared Spring Security filter chain without exposing a separate
 * servlet-container filter bean or introducing circular dependencies. Disabled in {@code worker}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class IdentitySecurityConfigurer {

    @Bean
    SecurityChainContribution identitySecurityContribution(
            AudienceResolver audienceResolver,
            SessionCookieCodec cookieCodec,
            SessionService sessionService,
            CsrfTokenService csrfTokenService,
            IdentityAuditHelper auditHelper,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver,
            AuthProperties properties,
            ObjectProvider<TrustedTenantContextPort> tenantContextProvider) {
        IdentityAuthFilter identityAuthFilter = new IdentityAuthFilter(
                audienceResolver, cookieCodec, sessionService, csrfTokenService, auditHelper, exceptionResolver);
        CorsConfigurationSource corsSource = buildStrictCorsSource(properties, tenantContextProvider);
        // IdentityAuthFilter runs before CorsFilter so invalid/null non-OPTIONS origins return structured RFC 9457
        // ProblemDetails (ORIGIN_REJECTED) and security audit records instead of plain-text Spring CORS rejections.
        return http -> http.cors(cors -> cors.configurationSource(corsSource))
                .addFilterBefore(identityAuthFilter, CorsFilter.class)
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.OPTIONS, "/api/v1/**")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf", "/api/v1/auth/session")
                        .permitAll()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/auth/register",
                                "/api/v1/auth/login",
                                "/api/v1/auth/verify-email",
                                "/api/v1/auth/verify-email/resend",
                                "/api/v1/auth/password/reset-request",
                                "/api/v1/auth/password/reset")
                        .permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/logout", "/api/v1/auth/mfa/**")
                        .hasAnyAuthority("STATE_AUTHENTICATED", "STATE_MFA_ENROLL_REQUIRED", "STATE_MFA_CHALLENGE")
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/workspaces")
                        .hasRole("MERCHANT"));
    }

    private static CorsConfigurationSource buildStrictCorsSource(
            AuthProperties properties, ObjectProvider<TrustedTenantContextPort> tenantContextProvider) {
        Set<String> staticOrigins = new LinkedHashSet<>();
        properties.trustedOrigins().merchant().forEach(o -> staticOrigins.add(AuthStartupValidator.canonicalOrigin(o)));
        properties.trustedOrigins().platform().forEach(o -> staticOrigins.add(AuthStartupValidator.canonicalOrigin(o)));
        properties.trustedOrigins().shopper().forEach(o -> staticOrigins.add(AuthStartupValidator.canonicalOrigin(o)));

        return request -> {
            String path = request.getRequestURI();
            if (path == null || !path.startsWith("/api/v1/")) {
                return null;
            }
            Set<String> allowed = new LinkedHashSet<>(staticOrigins);
            TrustedTenantContextPort tenantPort = tenantContextProvider.getIfAvailable();
            if (tenantPort != null) {
                try {
                    tenantPort
                            .resolveTrustedStorefrontTenant(request)
                            .ifPresent(ctx -> allowed.add(AuthStartupValidator.canonicalOrigin(ctx.canonicalOrigin())));
                } catch (CommerceOsException ignored) {
                    // Fail closed: do not add any storefront origin when tenancy verification rejects the request.
                }
            }
            CorsConfiguration config = new CorsConfiguration();
            config.setAllowedOrigins(new ArrayList<>(allowed));
            config.setAllowCredentials(true);
            config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
            config.setAllowedHeaders(List.of(
                    "Content-Type",
                    "X-CSRF-Token",
                    "X-Correlation-Id",
                    "X-Request-Id",
                    "X-Tenant-Id",
                    "If-Match",
                    "Idempotency-Key"));
            config.setExposedHeaders(List.of("ETag"));
            config.setMaxAge(3600L);
            return config;
        };
    }
}
