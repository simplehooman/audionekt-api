package com.audionekt.core

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Metadata for the spec springdoc serves at `/v3/api-docs` (importable into Postman). */
@Configuration(proxyBeanMethods = false)
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI = OpenAPI().info(Info().title("audionekt core API").version("v1"))
}
