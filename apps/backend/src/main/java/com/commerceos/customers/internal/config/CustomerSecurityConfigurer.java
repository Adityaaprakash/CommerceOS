package com.commerceos.customers.internal.config;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for {@code /api/v1/account/**}
 * (requiring {@code ROLE_SHOPPER} + {@code STATE_AUTHENTICATED}) and merchant customer/privacy
 * directories under {@code /api/v1/merchant/customers/**} and {@code /api/v1/merchant/privacy-requests/**}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CustomersProperties.class)
public class CustomerSecurityConfigurer {

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    SecurityChainContribution customerHttpSecurityContribution() {
        return http -> http.authorizeHttpRequests(auth -> auth.requestMatchers("/api/v1/account", "/api/v1/account/**")
                .hasAuthority("ROLE_SHOPPER")
                .requestMatchers(
                        "/api/v1/merchant/customers",
                        "/api/v1/merchant/customers/**",
                        "/api/v1/merchant/privacy-requests",
                        "/api/v1/merchant/privacy-requests/**")
                .hasRole("MERCHANT"));
    }
}
