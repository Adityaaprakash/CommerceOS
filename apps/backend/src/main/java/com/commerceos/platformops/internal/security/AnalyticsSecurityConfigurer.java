package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant analytics endpoints under
 * {@code /api/v1/merchant/analytics/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AnalyticsSecurityConfigurer {

    @Bean
    SecurityChainContribution merchantAnalyticsSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers(
                        "/api/v1/merchant/analytics",
                        "/api/v1/merchant/analytics/**",
                        "/api/v1/merchant/exports",
                        "/api/v1/merchant/exports/**")
                .hasRole("MERCHANT"));
    }
}
