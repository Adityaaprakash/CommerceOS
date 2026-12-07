package com.commerceos.checkout.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Registers fail-closed Spring Security authorization rules for checkout module shopper and
 * merchant endpoints.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CheckoutProperties.class)
public class CheckoutSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution checkoutHttpSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers("/api/v1/cart", "/api/v1/cart/**")
                .permitAll()
                .requestMatchers(HttpMethod.POST, "/api/v1/checkout/quote", "/api/v1/checkout/orders")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/api/v1/checkout/orders/*/status")
                .permitAll()
                .requestMatchers(
                        "/api/v1/merchant/tax-rules",
                        "/api/v1/merchant/tax-rules/**",
                        "/api/v1/merchant/coupons",
                        "/api/v1/merchant/coupons/**",
                        "/api/v1/merchant/shipping-zones",
                        "/api/v1/merchant/shipping-zones/**")
                .hasRole("MERCHANT"));
    }
}
