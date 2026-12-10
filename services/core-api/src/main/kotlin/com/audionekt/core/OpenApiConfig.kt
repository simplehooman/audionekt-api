package com.audionekt.core

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.HeaderParameter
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
     * Every state-changing endpoint requires `X-Audionekt-Client: bff` (ADR-0006, enforced by
     * `BffClientHeaderFilter`), so declare it on all POST/PUT/PATCH/DELETE operations.
     */
    @Bean
    fun bffClientHeader(): OpenApiCustomizer =
        OpenApiCustomizer { api ->
            api.paths?.values?.forEach { item ->
                listOfNotNull(item.post, item.put, item.patch, item.delete).forEach { op ->
                    val alreadyDeclared = op.parameters?.any { it.`in` == "header" && it.name == "X-Audionekt-Client" } == true
                    if (!alreadyDeclared) {
                        op.addParametersItem(
                            HeaderParameter()
                                .name("X-Audionekt-Client")
                                .description("Must be 'bff' for state-changing requests (ADR-0006)")
                                .required(true)
                                .schema(StringSchema()._enum(listOf("bff"))),
                        )
                    }
                }
            }
        }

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
