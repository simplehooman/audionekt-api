package com.audionekt.core.users

import com.audionekt.core.IntegrationTest
import com.audionekt.core.users.internal.BffClientHeaderFilter
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import kotlin.test.assertEquals

@TestPropertySource(properties = ["audionekt.auth.dev-login=true", "audionekt.auth.admin-identities=dev:boss"])
class ProfileIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @BeforeEach
    fun cleanUsers() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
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
        val value =
            response
                .getHeaders("Set-Cookie")
                .first { it.startsWith("AUDIONEKT_SESSION=") }
                .substringAfter("=")
                .substringBefore(";")
        val id = UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString())
        return Cookie("AUDIONEKT_SESSION", value) to id
    }

    private fun patchMe(
        cookie: Cookie?,
        body: String,
    ): ResultActionsDsl =
        mockMvc.patch("/me") {
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            cookie?.let { cookie(it) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun expectInvalid(
        cookie: Cookie,
        body: String,
        field: String,
    ) {
        patchMe(cookie, body).andExpect {
            status { isBadRequest() }
            content { contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON) }
            jsonPath("$.field") { value(field) }
        }
    }

    private fun metroId(): UUID = jdbc.sql("SELECT id FROM metros ORDER BY slug LIMIT 1").query(UUID::class.java).single()

    @Test
    fun `PATCH me edits every field and public profile reflects it`() {
        val (cookie, id) = login("maya")
        val metro = metroId()

        patchMe(
            cookie,
            """
            {
              "handle": "maya_beats",
              "display_name": "  Maya B  ",
              "bio": "Producer from Pilsen",
              "genres": ["Hip  Hop", "house", "hip hop", "chicago juke"],
              "roles": ["producer", "DJ"],
              "links": [{"label": "Bandcamp", "url": "https://maya.bandcamp.com"}],
              "home_metro_id": "$metro"
            }
            """,
        ).andExpect {
            status { isOk() }
            jsonPath("$.handle") { value("maya_beats") }
            jsonPath("$.display_name") { value("Maya B") }
            jsonPath("$.genres.length()") { value(3) }
            jsonPath("$.genres[0]") { value("hip hop") }
            jsonPath("$.genres[2]") { value("chicago juke") }
            jsonPath("$.roles[1]") { value("dj") }
            jsonPath("$.links[0].url") { value("https://maya.bandcamp.com") }
            jsonPath("$.home_metro_id") { value(metro.toString()) }
            jsonPath("$.is_admin") { value(false) }
        }

        mockMvc.get("/users/$id").andExpect {
            status { isOk() }
            jsonPath("$.handle") { value("maya_beats") }
            jsonPath("$.bio") { value("Producer from Pilsen") }
            jsonPath("$.home_metro_id") { value(metro.toString()) }
        }
        mockMvc.get("/users/by-handle/MAYA_BEATS").andExpect {
            status { isOk() }
            jsonPath("$.id") { value(id.toString()) }
        }

        // Partial update keeps other fields; explicit null clears bio and home metro.
        patchMe(cookie, """{"bio": null, "home_metro_id": null}""").andExpect {
            status { isOk() }
            jsonPath("$.handle") { value("maya_beats") }
            jsonPath("$.bio") { doesNotExist() }
            jsonPath("$.home_metro_id") { doesNotExist() }
            jsonPath("$.genres.length()") { value(3) }
        }
        patchMe(cookie, """{"bio": "back"}""").andExpect { status { isOk() } }
        patchMe(cookie, """{"bio": "   "}""").andExpect {
            status { isOk() }
            jsonPath("$.bio") { doesNotExist() }
        }
        patchMe(cookie, """{}""").andExpect {
            status { isOk() }
            jsonPath("$.handle") { value("maya_beats") }
        }
    }

    @Test
    fun `changing a handle frees the old one and conflicts are case-insensitive`() {
        val (maya, _) = login("maya")
        val (leo, _) = login("leo")

        patchMe(leo, """{"handle": "maya"}""").andExpect { status { isConflict() } }

        patchMe(maya, """{"handle": "maya_two"}""").andExpect { status { isOk() } }
        mockMvc.get("/users/by-handle/maya").andExpect { status { isNotFound() } }
        patchMe(leo, """{"handle": "maya"}""").andExpect { status { isOk() } }
        patchMe(leo, """{"handle": "maya_two"}""").andExpect { status { isConflict() } }

        // Re-saving your own handle is not a conflict.
        patchMe(leo, """{"handle": "maya"}""").andExpect { status { isOk() } }
    }

    @Test
    fun `every validation rule is enforced`() {
        val (cookie, _) = login("maya")

        expectInvalid(cookie, """{"handle": "ab"}""", "handle")
        expectInvalid(cookie, """{"handle": "${"a".repeat(31)}"}""", "handle")
        expectInvalid(cookie, """{"handle": "Maya"}""", "handle")
        expectInvalid(cookie, """{"handle": "maya-b"}""", "handle")
        expectInvalid(cookie, """{"handle": "admin"}""", "handle")
        expectInvalid(cookie, """{"handle": "me"}""", "handle")
        expectInvalid(cookie, """{"handle": "api"}""", "handle")
        patchMe(cookie, """{"handle": "${"a".repeat(30)}"}""").andExpect { status { isOk() } }
        patchMe(cookie, """{"handle": "a_1"}""").andExpect { status { isOk() } }

        expectInvalid(cookie, """{"display_name": "   "}""", "display_name")
        expectInvalid(cookie, """{"display_name": "${"x".repeat(51)}"}""", "display_name")

        expectInvalid(cookie, """{"bio": "${"b".repeat(501)}"}""", "bio")
        patchMe(cookie, """{"bio": "${"b".repeat(500)}"}""").andExpect { status { isOk() } }

        val elevenGenres = (1..11).joinToString { "\"g$it\"" }
        expectInvalid(cookie, """{"genres": [$elevenGenres]}""", "genres")
        expectInvalid(cookie, """{"genres": ["  "]}""", "genres")
        expectInvalid(cookie, """{"genres": ["${"g".repeat(31)}"]}""", "genres")
        val tenGenres = (1..10).joinToString { "\"g$it\"" }
        patchMe(cookie, """{"genres": [$tenGenres]}""").andExpect { status { isOk() } }

        expectInvalid(cookie, """{"roles": ["wizard"]}""", "roles")

        val nineLinks = (1..9).joinToString { """{"label": "l$it", "url": "https://example.com/$it"}""" }
        expectInvalid(cookie, """{"links": [$nineLinks]}""", "links")
        expectInvalid(cookie, """{"links": [{"label": "site", "url": "http://example.com"}]}""", "links")
        expectInvalid(cookie, """{"links": [{"label": "site", "url": "javascript:alert(1)"}]}""", "links")
        expectInvalid(cookie, """{"links": [{"label": "site", "url": "https://"}]}""", "links")
        expectInvalid(cookie, """{"links": [{"label": " ", "url": "https://example.com"}]}""", "links")
        val eightLinks = (1..8).joinToString { """{"label": "l$it", "url": "https://example.com/$it"}""" }
        patchMe(cookie, """{"links": [$eightLinks]}""").andExpect { status { isOk() } }

        expectInvalid(cookie, """{"home_metro_id": "${UUID.randomUUID()}"}""", "home_metro_id")
    }

    @Test
    fun `PATCH me needs a session and the BFF header`() {
        patchMe(null, """{"bio": "hi"}""").andExpect { status { isUnauthorized() } }

        val (cookie, _) = login("maya")
        mockMvc
            .patch("/me") {
                cookie(cookie)
                contentType = MediaType.APPLICATION_JSON
                content = """{"bio": "hi"}"""
            }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `public profiles never expose private fields`() {
        val (_, id) = login("boss")
        jdbc
            .sql(
                """
                INSERT INTO identities (user_id, provider, provider_user_id, provider_username)
                VALUES (:id, 'discord', 'secret-discord-id', 'secret_discord_name')
                """,
            ).param("id", id)
            .update()

        val expectedKeys =
            setOf("id", "handle", "display_name", "bio", "avatar_url", "genres", "roles", "links", "home_metro_id")
        val bodies =
            listOf(
                mockMvc.get("/users/$id"),
                mockMvc.get("/users/by-handle/boss"),
            ).map {
                it
                    .andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString
            }
        val batch =
            mockMvc
                .get("/users") { param("ids", id.toString()) }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString

        val profiles = bodies.map { objectMapper.readTree(it) } + objectMapper.readTree(batch)["items"].toList()
        assertEquals(3, profiles.size)
        for (profile in profiles) {
            val keys = profile.propertyNames().toSet()
            assertEquals(true, expectedKeys.containsAll(keys), "unexpected keys in $profile")
        }
        for (body in bodies + batch) {
            listOf("is_admin", "identities", "connections", "email", "secret-discord-id", "secret_discord_name", "provider")
                .forEach { assertEquals(false, body.contains(it), "'$it' leaked in $body") }
        }
    }

    @Test
    fun `batch lookup keeps request order, skips unknown ids and caps at 200`() {
        val (_, a) = login("alpha")
        val (_, b) = login("bravo")
        val unknown = UUID.randomUUID()

        mockMvc
            .get("/users") { param("ids", "$b,$unknown,$a,$b") }
            .andExpect {
                status { isOk() }
                jsonPath("$.items.length()") { value(2) }
                jsonPath("$.items[0].handle") { value("bravo") }
                jsonPath("$.items[1].handle") { value("alpha") }
            }

        val tooMany = (1..201).joinToString(",") { UUID.randomUUID().toString() }
        mockMvc.get("/users") { param("ids", tooMany) }.andExpect {
            status { isBadRequest() }
            jsonPath("$.field") { value("ids") }
        }
        mockMvc.get("/users") { param("ids", "not-a-uuid") }.andExpect { status { isBadRequest() } }
        mockMvc.get("/users") { param("ids", "") }.andExpect { status { isBadRequest() } }
        mockMvc.get("/users").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `unknown users are 404`() {
        mockMvc.get("/users/${UUID.randomUUID()}").andExpect { status { isNotFound() } }
        mockMvc.get("/users/by-handle/nobody").andExpect { status { isNotFound() } }
    }
}
