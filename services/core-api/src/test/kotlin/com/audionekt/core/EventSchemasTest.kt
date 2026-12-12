package com.audionekt.core

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EventSchemasTest {
    private fun envelope(
        summary: String = """{"actor_id":"6f1c2a52-0d5e-4d55-9a8b-0b6b8f0f6b10","actor_handle":"ann"}""",
        extra: String = "",
        userId: String = "8d2b7f0a-6a3e-4c7c-9a33-3c1f5b9e2d11",
    ) = """
        {"id":"0b9f2c1e-3a4d-4e5f-8a6b-7c8d9e0f1a2b","type":"notification.created","version":1,
         "occurred_at":"2026-12-11T18:00:00Z","producer":"core-api"$extra,
         "data":{"notification_id":"1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f","user_id":"$userId",
                 "kind":"friend_requested","created_at":"2026-12-11T18:00:00Z","summary":$summary}}
        """.trimIndent()

    @Test
    fun `a well-formed notification created envelope is valid`() {
        assertEquals(emptyList(), EventSchemas.errors("notification.created", 1, envelope()))
    }

    @Test
    fun `locations, unknown fields and malformed ids are rejected`() {
        assertTrue(EventSchemas.errors("notification.created", 1, envelope(summary = """{"lat":41.88,"lng":-87.63}""")).isNotEmpty())
        assertTrue(EventSchemas.errors("notification.created", 1, envelope(extra = ""","location":"41.88,-87.63"""")).isNotEmpty())
        assertTrue(EventSchemas.errors("notification.created", 1, envelope(userId = "not-a-uuid")).isNotEmpty())
    }
}
