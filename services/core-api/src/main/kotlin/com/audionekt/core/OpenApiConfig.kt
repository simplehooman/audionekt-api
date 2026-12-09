package com.audionekt.core

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import org.springdoc.core.customizers.OpenApiCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.PropertyNamingStrategies

/** Metadata for the spec springdoc serves at `/v3/api-docs` (importable into Postman). */
@Configuration(proxyBeanMethods = false)
class OpenApiConfig {
    @Bean
    fun openApi(): OpenAPI = OpenAPI().info(Info().title("audionekt core API").version("v1"))

    /**
     * springdoc names schema properties after the Kotlin properties (camelCase), but the API writes
     * snake_case (`spring.jackson.property-naming-strategy`), so rename them to what goes on the wire.
     */
    @Bean
    fun snakeCaseSchemas(): OpenApiCustomizer {
        fun snake(name: String): String = PropertyNamingStrategies.SNAKE_CASE.nameForField(null, null, name)
        return OpenApiCustomizer { api ->
            api.components?.schemas?.values?.forEach { schema ->
                schema.properties?.let { properties ->
                    schema.properties =
                        properties.entries.associateTo(LinkedHashMap()) { (name, property) -> snake(name) to property }
                }
                schema.required = schema.required?.map(::snake)
            }
        }
    }
}
