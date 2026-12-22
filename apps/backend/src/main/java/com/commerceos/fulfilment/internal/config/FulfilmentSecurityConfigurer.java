package com.commerceos.fulfilment.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Registers fail-closed Spring Security authorization rules for merchant fulfilment endpoints
 * under {@code /api/v1/merchant/shipments}, merchant shipping configuration, and opaque
 * {@code /api/v1/webhooks/shipping/*} webhook delivery.
 */
@Configuration(proxyBeanMethods = false)
public class FulfilmentSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution fulfilmentHttpSecurityContribution() {
        return http ->
                http.authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.POST, "/api/v1/webhooks/shipping/*")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/track/orders/*/shipments")
                        .permitAll()
                        .requestMatchers(
                                "/api/v1/merchant/shipments",
                                "/api/v1/merchant/shipments/**",
                                "/api/v1/merchant/integrations/shipping",
                                "/api/v1/merchant/integrations/shipping/**")
                        .hasRole("MERCHANT"));
    }
}
