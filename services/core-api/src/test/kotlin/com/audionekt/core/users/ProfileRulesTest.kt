package com.audionekt.core.users

import com.audionekt.core.users.internal.ProfileRules
import com.audionekt.core.users.internal.UpdateProfileRequest
import io.swagger.v3.oas.annotations.media.ArraySchema
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProfileRulesTest {
    @Test
    fun `OpenAPI role enum matches the fixed role list`() {
        val annotation = UpdateProfileRequest::class.java.getDeclaredField("roles").getAnnotation(ArraySchema::class.java)
        assertEquals(ProfileRules.ROLES, annotation.schema.allowableValues.toList())
    }

    @Test
    fun `controlled lists are lowercase and roles are sorted`() {
        assertTrue(ProfileRules.KNOWN_GENRES.all { it == it.lowercase() })
        assertTrue(ProfileRules.ROLES.all { it == it.lowercase() })
        assertEquals(ProfileRules.ROLES.sorted(), ProfileRules.ROLES)
        assertTrue(ProfileRules.RESERVED_HANDLES.containsAll(setOf("admin", "me", "api")))
    }

    @Test
    fun `genres are normalized and deduplicated`() {
        assertEquals(listOf("hip hop", "house"), ProfileRules.genres(listOf(" Hip   Hop ", "HOUSE", "hip hop")))
    }

    @Test
    fun `handle candidates from provider usernames are always valid handles`() {
        assertEquals(listOf("cool_dude", "cool_dude2", "cool_dude3"), ProfileRules.handleCandidates("Cool.Dude").take(3).toList())
        assertEquals("a_user", ProfileRules.handleCandidates("a").first())
        assertEquals("user2", ProfileRules.handleCandidates("...").first())
        assertEquals("admin2", ProfileRules.handleCandidates("Admin").first())
        val long = "x".repeat(40)
        ProfileRules.handleCandidates(long).take(12).forEach { assertEquals(it, ProfileRules.handle(it)) }
        assertEquals("x".repeat(28) + "10", ProfileRules.handleCandidates(long).elementAt(9))
    }

    @Test
    fun `provider display names are trimmed to the limit or fall back`() {
        assertEquals("fallback", ProfileRules.displayNameFrom("   ", "fallback"))
        assertEquals("fallback", ProfileRules.displayNameFrom(null, "fallback"))
        assertEquals("A B", ProfileRules.displayNameFrom(" A   B ", "x"))
        assertEquals(ProfileRules.DISPLAY_NAME_MAX, ProfileRules.displayNameFrom("y".repeat(80), "x").length)
    }
}
