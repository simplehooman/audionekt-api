package com.audionekt.core

import com.audionekt.core.users.internal.BffClientHeaderFilter
import com.launchdarkly.sdk.ContextKind
import com.launchdarkly.sdk.LDValue
import com.launchdarkly.sdk.server.integrations.TestData
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Flags fed by LaunchDarkly's in-memory `TestData` source; no network. */
@TestPropertySource(properties = ["audionekt.auth.dev-login=true", "audionekt.auth.admin-identities=dev:boss"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
class FeatureFlagsIntegrationTest : IntegrationTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class TestDataConfig {
        @Bean
        fun testData(): TestData = TestData.dataSource()
    }

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    @Autowired
    lateinit var featureFlags: FeatureFlags

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
    }

    @AfterEach
    fun resetFlag() {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(false))
    }

    private fun login(handle: String): Pair<Cookie, UUID> {
        val response =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"$handle"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
        val cookie =
            response
                .getHeaders("Set-Cookie")
                .first { it.startsWith("AUDIONEKT_SESSION=") }
                .substringAfter("=")
                .substringBefore(";")
        val id = UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString())
        return Cookie("AUDIONEKT_SESSION", cookie) to id
    }

    private fun diyShowsOnMe(cookie: Cookie): Boolean =
        objectMapper
            .readTree(
                mockMvc
                    .get("/me") { cookie(cookie) }
                    .andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString,
            )["features"]["diy-shows"]
            .asBoolean()

    @Test
    fun `an unknown or untargeted flag is off`() {
        val (cookie, _) = login("maya")
        assertFalse(diyShowsOnMe(cookie))
        assertEquals(mapOf("diy-shows" to false, "venue-shows" to false), featureFlags.all(null))
    }

    @Test
    fun `targeting a single user turns the flag on only for them`() {
        val (maya, mayaId) = login("maya")
        val (leo, _) = login("leo")
        testData.update(
            testData
                .flag(Flag.DIY_SHOWS.key)
                .booleanFlag()
                .variationForKey(ContextKind.DEFAULT, mayaId.toString(), true)
                .fallthroughVariation(false),
        )

        assertTrue(diyShowsOnMe(maya))
        assertFalse(diyShowsOnMe(leo))
        assertFalse(featureFlags.isEnabled(Flag.DIY_SHOWS, null))
    }

    @Test
    fun `is_admin is a targetable context attribute and anonymous stays off`() {
        val (boss, bossId) = login("boss")
        val (maya, _) = login("maya")
        testData.update(
            testData
                .flag(Flag.DIY_SHOWS.key)
                .booleanFlag()
                .ifMatch("is_admin", LDValue.of(true))
                .thenReturn(true)
                .fallthroughVariation(false),
        )

        assertTrue(diyShowsOnMe(boss))
        assertFalse(diyShowsOnMe(maya))
        assertTrue(featureFlags.isEnabled(Flag.DIY_SHOWS, FlagUser(bossId, isAdmin = true)))
        assertFalse(featureFlags.isEnabled(Flag.DIY_SHOWS, null))
    }

    @Test
    fun `dev login response carries the evaluated flags`() {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(true))
        mockMvc
            .post("/auth/dev-login") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = """{"handle":"maya"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.features['diy-shows']") { value(true) }
            }
    }
}
