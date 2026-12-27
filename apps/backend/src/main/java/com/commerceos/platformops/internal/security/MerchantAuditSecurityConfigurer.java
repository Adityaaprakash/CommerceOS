package com.commerceos.platformops.internal.security;

import com.commerceos.shared.security.SecurityChainContribution;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers fail-closed Spring Security authorization rules for read-only merchant audit endpoints
 * under {@code /api/v1/merchant/audit-logs/**}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MerchantAuditSecurityConfigurer {

    @Bean
    SecurityChainContribution merchantAuditSecurityContribution() {
        return http -> http.authorizeHttpRequests(
                auth -> auth.requestMatchers("/api/v1/merchant/audit-logs", "/api/v1/merchant/audit-logs/**")
                        .hasRole("MERCHANT"));
    }
}
