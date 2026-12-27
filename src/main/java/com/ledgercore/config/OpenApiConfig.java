package com.ledgercore.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 3 metadata configuration. Endpoints remain disabled by default unless
 * {@code springdoc.api-docs.enabled=true} is explicitly configured.
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI ledgerCoreOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("LedgerCore API")
                        .version("v1")
                        .description("Double-entry financial ledger, RS256 JWKS identity provider, and transactional outbox service."))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"))
                .components(new Components().addSecuritySchemes("bearerAuth",
                        new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT")));
    }
}
