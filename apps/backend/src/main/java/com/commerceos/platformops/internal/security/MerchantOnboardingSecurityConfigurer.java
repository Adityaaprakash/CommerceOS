package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant onboarding readiness
 * and isolated TEST checkout endpoints under {@code /api/v1/merchant/onboarding/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantOnboardingSecurityConfigurer {

    @Bean
    SecurityChainContribution merchantOnboardingSecurityContribution() {
        return http -> http.authorizeHttpRequests(
                auth -> auth.requestMatchers("/api/v1/merchant/onboarding", "/api/v1/merchant/onboarding/**")
                        .hasRole("MERCHANT"));
    }
}
