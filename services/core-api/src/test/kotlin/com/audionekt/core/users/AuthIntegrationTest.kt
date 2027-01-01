package com.audionekt.core.users

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.IntegrationTest
import com.audionekt.core.users.api.UnauthorizedException
import com.audionekt.core.users.api.UsersApi
import com.audionekt.core.users.internal.BffClientHeaderFilter
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthDefaultIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var featureFlags: FeatureFlags

    @Test
    fun `without an SDK key LaunchDarkly is offline and every flag is off`() {
        assertEquals(mapOf("diy-shows" to false, "venue-shows" to false), featureFlags.all(null))
        assertFalse(featureFlags.isEnabled(Flag.DIY_SHOWS, FlagUser(UUID.randomUUID(), isAdmin = true)))
        assertFalse(featureFlags.isEnabled(Flag.VENUE_SHOWS, FlagUser(UUID.randomUUID(), isAdmin = true)))
    }

    @Test
    fun `unauthenticated GET me returns 401`() {
        mockMvc.get("/me").andExpect {
            status { isUnauthorized() }
        }
    }

    @Test
    fun `dev login is off by default`() {
        mockMvc
            .post("/auth/dev-login") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = """{"handle":"arun"}"""
            }.andExpect {
                status { isNotFound() }
            }
    }

    @Test
    fun `state-changing request without X-Audionekt-Client header gets 403`() {
        mockMvc
            .post("/auth/logout")
            .andExpect {
                status { isForbidden() }
                content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            }

        mockMvc
            .post("/auth/dev-login") {
                header(BffClientHeaderFilter.HEADER_NAME, "wrong")
                contentType = MediaType.APPLICATION_JSON
                content = """{"handle":"arun"}"""
            }.andExpect {
                status { isForbidden() }
            }
    }

    @Test
    fun `core API sends no CORS headers`() {
        val response =
            mockMvc
                .get("/places") {
                    header("Origin", "https://evil.example")
                }.andExpect {
                    status { isOk() }
                }.andReturn()
                .response

        assertNull(response.getHeader("Access-Control-Allow-Origin"))
        assertNull(response.getHeader("Access-Control-Allow-Credentials"))
    }
}

@TestPropertySource(
    properties = [
        "audionekt.auth.dev-login=true",
        "audionekt.auth.admin-identities=discord:12345,dev:arun",
        "audionekt.auth.cookie-secure=true",
    ],
)
class AuthDevLoginIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var usersApi: UsersApi

    @BeforeEach
    fun cleanUsers() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
    }

    @Test
    fun `dev login starts a persisted session, GET me works, and logout invalidates it`() {
        val loginResult =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"maya"}"""
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.handle") { value("maya") }
                    jsonPath("$.display_name") { value("maya") }
                    jsonPath("$.is_admin") { value(false) }
                }.andReturn()

        val setCookie = loginResult.response.getHeaders("Set-Cookie").firstOrNull { it.startsWith("AUDIONEKT_SESSION=") }
        assertNotNull(setCookie, "expected AUDIONEKT_SESSION Set-Cookie header")
        assertTrue(setCookie.contains("HttpOnly"), "cookie must be HttpOnly: $setCookie")
        assertTrue(setCookie.contains("SameSite=Lax"), "cookie must be SameSite=Lax: $setCookie")
        assertTrue(setCookie.contains("Secure"), "cookie must be Secure outside local: $setCookie")

        val cookieValue = setCookie.substringAfter("AUDIONEKT_SESSION=").substringBefore(";")
        assertFalse(cookieValue.contains("."), "session cookie should be opaque, not a JWT: $cookieValue")
        val sessionCookie = Cookie("AUDIONEKT_SESSION", cookieValue)

        val persistedSessions = jdbc.sql("SELECT count(*) FROM spring_session").query(Int::class.java).single()
        assertEquals(1, persistedSessions)

        mockMvc
            .get("/me") {
                cookie(sessionCookie)
            }.andExpect {
                status { isOk() }
                jsonPath("$.handle") { value("maya") }
                jsonPath("$.is_admin") { value(false) }
                jsonPath("$.features['diy-shows']") { value(false) }
            }

        mockMvc
            .post("/auth/logout") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                cookie(sessionCookie)
            }.andExpect {
                status { isNoContent() }
            }

        mockMvc
            .get("/me") {
                cookie(sessionCookie)
            }.andExpect {
                status { isUnauthorized() }
            }

        val remainingSessions = jdbc.sql("SELECT count(*) FROM spring_session").query(Int::class.java).single()
        assertEquals(0, remainingSessions)
    }

    @Test
    fun `dev login reuses existing user case-insensitively and marks configured admin identities`() {
        val firstId =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"Arun"}"""
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.handle") { value("Arun") }
                    jsonPath("$.is_admin") { value(true) }
                }.andReturn()
                .response.contentAsString

        val secondId =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"arun"}"""
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.is_admin") { value(true) }
                }.andReturn()
                .response.contentAsString

        assertEquals(firstId, secondId)

        val userId = jdbc.sql("SELECT id FROM users WHERE lower(handle) = 'arun'").query(UUID::class.java).single()
        val summary = usersApi.findSummary(userId)
        assertNotNull(summary)
        assertEquals("Arun", summary.handle)
        assertEquals(mapOf(userId to summary), usersApi.findSummaries(listOf(userId, UUID.randomUUID())))
        assertEquals(emptyMap(), usersApi.findSummaries(emptyList()))
        assertNull(usersApi.currentUser())
        assertFailsWith<UnauthorizedException> { usersApi.requireCurrentUser() }
    }

    @Test
    fun `dev login rejects blank handle and conflicting handle from another provider`() {
        mockMvc
            .post("/auth/dev-login") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = """{"handle":"   "}"""
            }.andExpect {
                status { isBadRequest() }
            }

        jdbc
            .sql("INSERT INTO users (handle, display_name) VALUES ('taken_user', 'Taken')")
            .update()

        mockMvc
            .post("/auth/dev-login") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = """{"handle":"TAKEN_USER"}"""
            }.andExpect {
                status { isConflict() }
            }
    }
}
