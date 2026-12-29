package com.webhookrelay.web;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@OpenAPIDefinition(info = @Info(title = "Webhook Relay", version = "1",
		description = "Receives signed webhooks, stores them and delivers them at least once"))
@SecurityScheme(name = "admin", type = SecuritySchemeType.HTTP, scheme = "basic")
class OpenApiConfig {

}
