package com.commerceos.shared.internal.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "springdoc.api-docs", name = "enabled", havingValue = "true")
public class OpenApiConfig {

    @Bean
    OpenAPI commerceOsOpenApi() {
        return new OpenAPI()
                .servers(List.of(new Server().url("/").description("Same-origin CommerceOS API proxy")))
                .info(
                        new Info()
                                .title("CommerceOS Platform API")
                                .version("v1")
                                .description(
                                        "Domain-neutral multi-tenant CommerceOS API contract baseline (local/restricted access only)"));
    }

    @Bean
    OpenApiCustomizer excludeInternalEndpointsCustomizer() {
        return openApi -> {
            if (openApi.getPaths() != null) {
                openApi.getPaths().entrySet().removeIf(entry -> entry.getKey().startsWith("/internal"));
            }
        };
    }
}
