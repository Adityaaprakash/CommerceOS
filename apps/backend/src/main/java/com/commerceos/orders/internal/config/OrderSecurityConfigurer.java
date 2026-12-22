package com.commerceos.orders.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * Registers fail-closed Spring Security authorization rules for merchant order endpoints under
 * {@code /api/v1/merchant/orders} and verified guest tracking routes under {@code /api/v1/track}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OrderProperties.class)
public class OrderSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution ordersHttpSecurityContribution() {
        return http -> http.authorizeHttpRequests(
                auth -> auth.requestMatchers(HttpMethod.POST, "/api/v1/track/challenges", "/api/v1/track/verify")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/track/orders/*")
                        .permitAll()
                        .requestMatchers(
                                "/api/v1/merchant/orders",
                                "/api/v1/merchant/orders/**",
                                "/api/v1/merchant/cancellations",
                                "/api/v1/merchant/cancellations/**",
                                "/api/v1/merchant/returns",
                                "/api/v1/merchant/returns/**",
                                "/api/v1/merchant/exchanges",
                                "/api/v1/merchant/exchanges/**",
                                "/api/v1/merchant/invoices",
                                "/api/v1/merchant/invoices/**",
                                "/api/v1/merchant/credit-notes",
                                "/api/v1/merchant/credit-notes/**")
                        .hasRole("MERCHANT"));
    }
}
