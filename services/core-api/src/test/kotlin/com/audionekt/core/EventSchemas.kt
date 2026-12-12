package com.audionekt.core

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.SpecificationVersion
import java.nio.file.Files
import java.nio.file.Path

/** Validates event messages against the JSON Schemas in `packages/contracts/events`. */
object EventSchemas {
    private const val BASE = "https://audionekt.com/contracts/events/"

    private val registry: SchemaRegistry by lazy {
        val dir =
            requireNotNull(System.getProperty("audionekt.events.schema-dir")) {
                "audionekt.events.schema-dir is not set (configured in build.gradle.kts)"
            }
        SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12) {
            it
                .schemas { iri -> iri.takeIf { it.startsWith(BASE) }?.let { Files.readString(Path.of(dir, it.removePrefix(BASE))) } }
                .schemaRegistryConfig(SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build())
        }
    }

    /** Errors validating [json] against `<type>.v<version>.json`; empty when it's valid. */
    fun errors(
        type: String,
        version: Int,
        json: String,
    ): List<String> =
        registry
            .getSchema(SchemaLocation.of("$BASE$type.v$version.json"))
            .validate(json, InputFormat.JSON)
            .map { it.toString() }
}
