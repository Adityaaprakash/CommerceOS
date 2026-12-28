package com.commerceos.shared.internal.web;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Fail-closed HTTP security baseline inside shared kernel web infrastructure.
 * Audience-scoped authentication, CSRF, and origin protections are plugged in via
 * {@link SecurityChainContribution} without introducing shared-to-domain dependencies.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver,
            ObjectProvider<SecurityChainContribution> contributions,
            @Value("${springdoc.api-docs.enabled:false}") boolean openApiEnabled,
            @Value("${management.server.port:0}") int managementPort,
            @Value("${server.port:8080}") int serverPort)
            throws Exception {
        http.httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(
                                (req, res, authEx) -> exceptionResolver.resolveException(req, res, null, authEx))
                        .accessDeniedHandler(
                                (req, res, deniedEx) -> exceptionResolver.resolveException(req, res, null, deniedEx)))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/actuator/health", "/actuator/health/**")
                            .permitAll();
                    // Permit metrics/prometheus scrapes strictly on the dedicated internal management port.
                    if (managementPort > 0 && managementPort != serverPort) {
                        auth.requestMatchers(req -> isInternalManagementMetricsRequest(req, managementPort))
                                .permitAll();
                    }
                    if (openApiEnabled) {
                        auth.requestMatchers("/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**")
                                .permitAll();
                    }
                });

        for (SecurityChainContribution contribution : contributions) {
            contribution.customize(http);
        }

        http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll());
        return http.build();
    }

    private static boolean isInternalManagementMetricsRequest(
            jakarta.servlet.http.HttpServletRequest req, int managementPort) {
        if (req.getLocalPort() != managementPort) {
            return false;
        }
        String uri = req.getRequestURI();
        return "/actuator/prometheus".equals(uri)
                || "/actuator/metrics".equals(uri)
                || (uri != null && uri.startsWith("/actuator/metrics/"));
    }

    @Bean
    AuthenticationManager noopAuthenticationManager() {
        return authentication -> {
            throw new UnsupportedOperationException("Direct AuthenticationManager login is disabled; use AuthService");
        };
    }
}
