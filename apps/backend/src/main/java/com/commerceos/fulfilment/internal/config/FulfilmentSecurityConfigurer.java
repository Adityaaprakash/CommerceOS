package com.commerceos.fulfilment.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant fulfilment endpoints
 * under {@code /api/v1/merchant/shipments}.
 */
@Configuration(proxyBeanMethods = false)
public class FulfilmentSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution fulfilmentHttpSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers(
                        "/api/v1/merchant/shipments",
                        "/api/v1/merchant/shipments/**",
                        "/api/v1/merchant/integrations/shipping",
                        "/api/v1/merchant/integrations/shipping/**")
                .hasRole("MERCHANT"));
    }
}
