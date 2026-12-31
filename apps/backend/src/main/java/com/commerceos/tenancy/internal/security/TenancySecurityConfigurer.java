package com.commerceos.tenancy.internal.security;

import com.commerceos.shared.error.ApiErrorCode;
import com.commerceos.shared.error.CommerceOsException;
import com.commerceos.shared.security.SecurityChainContribution;
import com.commerceos.tenancy.application.MerchantAuthorizationGuard;
import com.commerceos.tenancy.internal.config.TenancyProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Registers fail-closed security controls for internal tenancy endpoints
 * ({@code /internal/domains/tls-eligible}) and merchant workspace authorization filtering
 * ({@code /api/v1/merchant/**}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class TenancySecurityConfigurer {

    public static final String HEADER_INTERNAL_CONTROL_TOKEN = "X-Internal-Control-Token";
    private static final String ROLE_INTERNAL_CONTROL = "ROLE_INTERNAL_CONTROL";
    private static final Set<String> END_USER_COOKIE_PREFIXES =
            Set.of("__Host-cos_shopper", "__Host-cos_merchant", "__Host-cos_platform");

    @Bean
    SecurityChainContribution tenancyInternalSecurityContribution(
            TenancyProperties properties,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        InternalControlAuthFilter filter = new InternalControlAuthFilter(properties, exceptionResolver);
        return http -> http.addFilterBefore(filter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                HttpMethod.GET, "/internal/domains/tls-eligible", "/internal/domains/routing-target")
                        .hasAuthority(ROLE_INTERNAL_CONTROL)
                        .requestMatchers(HttpMethod.POST, "/internal/domains/tls-status")
                        .hasAuthority(ROLE_INTERNAL_CONTROL)
                        .requestMatchers("/internal/**")
                        .denyAll());
    }

    @Bean
    SecurityChainContribution merchantWorkspaceSecurityContribution(
            MerchantAuthorizationGuard authorizationGuard,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        MerchantWorkspaceFilter workspaceFilter = new MerchantWorkspaceFilter(authorizationGuard, exceptionResolver);
        return http -> http.addFilterBefore(workspaceFilter, AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                HttpMethod.POST, "/api/v1/platform/signup", "/api/v1/platform/signup/provision")
                        .permitAll()
                        .requestMatchers(
                                "/api/v1/merchant/staff",
                                "/api/v1/merchant/staff/invitations",
                                "/api/v1/merchant/staff/invitations/accept",
                                "/api/v1/merchant/staff/**",
                                "/api/v1/merchant/settings",
                                "/api/v1/merchant/settings/**",
                                "/api/v1/merchant/domains",
                                "/api/v1/merchant/domains/**")
                        .hasRole("MERCHANT"));
    }

    static final class InternalControlAuthFilter extends OncePerRequestFilter {

        private final TenancyProperties properties;
        private final CidrMatcher trustedInternalCidrs;
        private final HandlerExceptionResolver exceptionResolver;

        InternalControlAuthFilter(TenancyProperties properties, HandlerExceptionResolver exceptionResolver) {
            this.properties = Objects.requireNonNull(properties, "properties must not be null");
            this.trustedInternalCidrs = CidrMatcher.parse(properties.trustedInternalCidrs());
            this.exceptionResolver = Objects.requireNonNull(exceptionResolver, "exceptionResolver must not be null");
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            return path == null || !path.startsWith("/internal/");
        }

        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
                throws ServletException, IOException {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
            response.setHeader(HttpHeaders.PRAGMA, "no-cache");

            try {
                rejectEndUserCookies(request);
                verifySourceIpIfRestricted(request);
                verifyInternalToken(request);

                UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                        "internal-tls-control", null, List.of(new SimpleGrantedAuthority(ROLE_INTERNAL_CONTROL)));
                SecurityContextHolder.getContext().setAuthentication(auth);
                filterChain.doFilter(request, response);
            } catch (CommerceOsException ex) {
                SecurityContextHolder.clearContext();
                exceptionResolver.resolveException(request, response, null, ex);
            }
        }

        private void rejectEndUserCookies(HttpServletRequest request) {
            Cookie[] cookies = request.getCookies();
            if (cookies == null) {
                return;
            }
            for (Cookie cookie : cookies) {
                if (cookie != null
                        && cookie.getName() != null
                        && (END_USER_COOKIE_PREFIXES.contains(cookie.getName())
                                || cookie.getName().endsWith("_csrf"))) {
                    throw CommerceOsException.forbidden(
                            "End-user cookies are forbidden on internal control endpoints.");
                }
            }
        }

        private void verifySourceIpIfRestricted(HttpServletRequest request) {
            if (!trustedInternalCidrs.isEmpty() && !trustedInternalCidrs.matches(request.getRemoteAddr())) {
                throw CommerceOsException.forbidden("Caller IP is not allowlisted for internal control boundary.");
            }
        }

        private void verifyInternalToken(HttpServletRequest request) {
            String expected = properties.internalControlToken();
            if (expected == null || expected.isBlank()) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Internal control boundary is disabled.");
            }
            List<String> providedValues = Collections.list(request.getHeaders(HEADER_INTERNAL_CONTROL_TOKEN));
            if (providedValues.isEmpty()) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Internal control authentication is required.");
            }
            if (providedValues.size() > 1) {
                throw CommerceOsException.forbidden("Duplicate internal control credential headers are rejected.");
            }
            String provided = providedValues.getFirst();
            if (provided == null || provided.isBlank()) {
                throw CommerceOsException.of(
                        ApiErrorCode.AUTHENTICATION_REQUIRED, "Internal control authentication is required.");
            }
            boolean match = MessageDigest.isEqual(
                    expected.trim().getBytes(StandardCharsets.UTF_8),
                    provided.trim().getBytes(StandardCharsets.UTF_8));
            if (!match) {
                throw CommerceOsException.forbidden("Invalid internal control credential.");
            }
        }
    }
}
