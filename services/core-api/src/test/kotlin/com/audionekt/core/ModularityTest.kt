package com.audionekt.core

import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules
import kotlin.test.assertEquals

class ModularityTest {
    private val modules = ApplicationModules.of(CoreApiApplication::class.java)

    @Test
    fun `core API has the six domain modules`() {
        assertEquals(
            setOf("users", "social", "places", "events", "listings", "notifications"),
            modules.map { it.identifier.toString() }.toSet(),
        )
    }

    @Test
    fun `modules only depend on each other's public api package`() {
        modules.verify()
    }

    @Test
    fun `each module exposes an api named interface`() {
        modules.forEach { module ->
            assertEquals(
                listOf("api"),
                module.namedInterfaces.filter { !it.isUnnamed }.map { it.name },
                "module ${module.identifier}",
            )
        }
    }
}
