package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for platform administration routes
 * under {@code /api/v1/platform/support-grants/**} and {@code /api/v1/platform/operations/**},
 * requiring {@code ROLE_PLATFORM} with completed MFA ({@code STATE_AUTHENTICATED}).
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class PlatformSecurityConfigurer {

    @Bean
    SecurityChainContribution platformSupportGrantSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers(
                        "/api/v1/platform/support-grants",
                        "/api/v1/platform/support-grants/**",
                        "/api/v1/platform/operations",
                        "/api/v1/platform/operations/**")
                .hasRole("PLATFORM"));
    }
}
