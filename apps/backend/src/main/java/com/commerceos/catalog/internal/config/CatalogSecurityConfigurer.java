package com.commerceos.catalog.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for merchant catalog and size-guide
 * endpoints under {@code /api/v1/merchant/products/**} and {@code /api/v1/merchant/size-guides/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class CatalogSecurityConfigurer {

    @Bean
    SecurityChainContribution catalogMerchantSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers(
                        "/api/v1/merchant/products",
                        "/api/v1/merchant/products/**",
                        "/api/v1/merchant/size-guides",
                        "/api/v1/merchant/size-guides/**",
                        "/api/v1/merchant/attributes",
                        "/api/v1/merchant/attributes/**",
                        "/api/v1/merchant/categories",
                        "/api/v1/merchant/categories/**",
                        "/api/v1/merchant/collections",
                        "/api/v1/merchant/collections/**",
                        "/api/v1/merchant/addons",
                        "/api/v1/merchant/addons/**",
                        "/api/v1/merchant/media/**")
                .hasRole("MERCHANT"));
    }
}
