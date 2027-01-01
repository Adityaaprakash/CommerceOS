package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Registers fail-closed Spring Security authorization rules for merchant SaaS subscription
 * endpoints under {@code /api/v1/merchant/subscription/**} and the raw-body HMAC-authenticated
 * platform billing webhook endpoint {@code POST /api/v1/webhooks/subscription-billing}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantSubscriptionSecurityConfigurer {

    @Bean
    SecurityChainContribution merchantSubscriptionSecurityContribution() {
        return http -> http.authorizeHttpRequests(
                auth -> auth.requestMatchers(HttpMethod.POST, "/api/v1/webhooks/subscription-billing")
                        .permitAll()
                        .requestMatchers("/api/v1/merchant/subscription", "/api/v1/merchant/subscription/**")
                        .hasRole("MERCHANT"));
    }
}
