package com.audionekt.core

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The committed spec in packages/contracts/openapi (which the BFF generates its client from)
 * matches what the app serves. `./gradlew updateOpenApi` rewrites the file instead of comparing.
 */
class OpenApiContractTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    private val file: Path =
        Path.of(
            requireNotNull(System.getProperty("audionekt.openapi.file")) {
                "audionekt.openapi.file is not set (configured in build.gradle.kts)"
            },
        )

    @Test
    fun `committed OpenAPI spec matches the served one`() {
        val served =
            mockMvc
                .get("/v3/api-docs")
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        val spec = format(served)
        if (System.getProperty("audionekt.openapi.update") == "true") {
            Files.createDirectories(file.parent)
            Files.writeString(file, spec)
            return
        }
        assertTrue(Files.exists(file), "$file is missing: run ./gradlew updateOpenApi in services/core-api")
        assertEquals(
            Files.readString(file),
            spec,
            "$file is out of date with /v3/api-docs: run ./gradlew updateOpenApi in services/core-api and commit it",
        )
    }

    @Test
    fun `schema property names are the snake_case the API writes`() {
        val schemas =
            mapper.readTree(
                mockMvc
                    .get("/v3/api-docs")
                    .andReturn()
                    .response.contentAsString,
            )["components"]["schemas"]
        val names = schemas.properties().flatMap { (_, schema) -> schema["properties"]?.propertyNames() ?: emptySet() }
        assertTrue("postal_code" in names && "next_cursor" in names, "$names")
        assertEquals(emptyList(), names.filter { name -> name.any { it.isUpperCase() } })
    }

    private val mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()

    /** Pretty-printed, with every object's keys sorted, so the committed file diffs cleanly. */
    private fun format(json: String): String =
        mapper.writeValueAsString(sorted(mapper.readValue(json, Any::class.java))).replace("\r\n", "\n") + "\n"

    private fun sorted(value: Any?): Any? =
        when (value) {
            is Map<*, *> -> value.entries.associate { (k, v) -> k.toString() to sorted(v) }.toSortedMap()
            is List<*> -> value.map { sorted(it) }
            else -> value
        }
}
