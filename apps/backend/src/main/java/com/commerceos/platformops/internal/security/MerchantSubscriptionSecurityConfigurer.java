package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant SaaS subscription
 * endpoints under {@code /api/v1/merchant/subscription/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantSubscriptionSecurityConfigurer {

    @Bean
    SecurityChainContribution merchantSubscriptionSecurityContribution() {
        return http -> http.authorizeHttpRequests(
                auth -> auth.requestMatchers("/api/v1/merchant/subscription", "/api/v1/merchant/subscription/**")
                        .hasRole("MERCHANT"));
    }
}
