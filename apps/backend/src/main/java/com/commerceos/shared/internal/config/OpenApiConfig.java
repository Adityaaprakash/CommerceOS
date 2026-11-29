package com.commerceos.shared.internal.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "springdoc.api-docs", name = "enabled", havingValue = "true")
public class OpenApiConfig {

    @Bean
    OpenAPI commerceOsOpenApi() {
        return new OpenAPI()
                .info(
                        new Info()
                                .title("CommerceOS Platform API")
                                .version("v1")
                                .description(
                                        "Domain-neutral multi-tenant CommerceOS API contract baseline (local/restricted access only)"));
    }
}
