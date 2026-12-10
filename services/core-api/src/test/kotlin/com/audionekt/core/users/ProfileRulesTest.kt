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
}
