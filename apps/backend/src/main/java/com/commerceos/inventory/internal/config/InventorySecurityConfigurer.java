package com.commerceos.inventory.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant inventory endpoints under
 * {@code /api/v1/merchant/inventory/**} and {@code /api/v1/merchant/stock-locations/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class InventorySecurityConfigurer {

    @Bean
    SecurityChainContribution inventoryMerchantSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers(
                        "/api/v1/merchant/inventory",
                        "/api/v1/merchant/inventory/**",
                        "/api/v1/merchant/stock-locations",
                        "/api/v1/merchant/stock-locations/**")
                .hasRole("MERCHANT"));
    }
}
