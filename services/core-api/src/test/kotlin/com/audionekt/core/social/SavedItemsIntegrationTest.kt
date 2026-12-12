package com.audionekt.core.social

import com.audionekt.core.FeatureFlagsIntegrationTest
import com.audionekt.core.Flag
import com.audionekt.core.IntegrationTest
import com.audionekt.core.users.internal.BffClientHeaderFilter
import com.launchdarkly.sdk.server.integrations.TestData
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
class SavedItemsIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    private val start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.SECONDS)

    private class User(
        val id: UUID,
        val sessionCookie: Cookie,
    )

    @BeforeEach
    fun setUp() {
        flag(true)
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE shows, venues, place_sources, places CASCADE").update()
    }

    @AfterEach
    fun resetFlag() = flag(false)

    private fun flag(on: Boolean) {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(on))
    }

    private fun login(handle: String): User {
        val response =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"$handle"}"""
                }.andReturn()
                .response
        val value = response.getHeaders("Set-Cookie").first { it.startsWith("AUDIONEKT_SESSION=") }
        return User(
            UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString()),
            Cookie("AUDIONEKT_SESSION", value.substringAfter("=").substringBefore(";")),
        )
    }

    private fun User.put(path: String): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.put(path) {
            cookie(c)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
        }
    }

    private fun User.delete(path: String): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.delete(path) {
            cookie(c)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
        }
    }

    private fun User.get(path: String): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.get(path) { cookie(c) }
    }

    private fun User.post(
        path: String,
        body: String,
    ): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.post(path) {
            cookie(c)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }
    }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)

    private fun User.saved(query: String = ""): List<String> =
        get("/me/saved$query").json()["items"].toList().map { "${it["type"].asString()}:${it["id"].asString()}" }

    private fun venue(): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'Empty Bottle', ST_SetSRID(ST_MakePoint(-87.6865, 41.9002), 4326)::geography, id, 'ticketmaster', :sid
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("sid", UUID.randomUUID().toString())
            .query(UUID::class.java)
            .single()

    private fun listedShow(venueId: UUID): UUID =
        jdbc
            .sql(
                """
                INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, source, source_id)
                VALUES (:venue, 'Listed', :start, :date, 'America/Chicago', 'ticketmaster', :sid) RETURNING id
                """,
            ).param("venue", venueId)
            .param("start", start)
            .param("date", start.toLocalDate())
            .param("sid", UUID.randomUUID().toString())
            .query(UUID::class.java)
            .single()

    private fun place(): UUID =
        jdbc
            .sql(
                """
                INSERT INTO places (name, category, location, metro_id)
                SELECT 'Studio', 'recording_studio', ST_SetSRID(ST_MakePoint(-87.7, 41.92), 4326)::geography, id
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).query(UUID::class.java)
            .single()

    private fun friendsOnlyShow(host: User): UUID =
        host
            .post(
                "/shows",
                """{"name":"Basement","starts_at":"$start","location":{"lat":41.9231,"lng":-87.7093},""" +
                    """"waiver_version":"v1","visibility":"friends"}""",
            ).andExpect { status { isCreated() } }
            .json()["id"]
            .asString()
            .let(UUID::fromString)

    @Test
    fun `save, save again, list and unsave`() {
        val ann = login("ann")
        val venueId = venue()
        val showId = listedShow(venueId)
        val placeId = place()

        ann.put("/me/saved/show/$showId").andExpect { status { isNoContent() } }
        ann.put("/me/saved/show/$showId").andExpect { status { isNoContent() } }
        ann.put("/me/saved/venue/$venueId").andExpect { status { isNoContent() } }
        ann.put("/me/saved/place/$placeId").andExpect { status { isNoContent() } }
        assertEquals(1, jdbc.sql("SELECT count(*) FROM saved_items WHERE item_type = 'show'").query(Int::class.java).single())

        assertEquals(listOf("place:$placeId", "venue:$venueId", "show:$showId"), ann.saved())
        assertEquals(listOf("venue:$venueId"), ann.saved("?type=venue"))
        ann.get("/me/saved").andExpect { jsonPath("$.items[0].saved_at") { isString() } }

        ann.delete("/me/saved/venue/$venueId").andExpect { status { isNoContent() } }
        ann.delete("/me/saved/venue/$venueId").andExpect { status { isNoContent() } }
        assertEquals(listOf("place:$placeId", "show:$showId"), ann.saved())

        // Saved items are per user.
        assertEquals(emptyList<String>(), login("bob").saved())
    }

    @Test
    fun `ids returns which of them the viewer saved, in one lookup`() {
        val ann = login("ann")
        val host = login("host")
        val venueId = venue()
        val showId = listedShow(venueId)
        val placeId = place()
        val unsaved = place()
        val unknown = UUID.randomUUID()
        for (path in listOf("show/$showId", "venue/$venueId", "place/$placeId")) ann.put("/me/saved/$path")
        login("bob").put("/me/saved/place/$unsaved")

        assertEquals(
            listOf("place:$placeId", "venue:$venueId", "show:$showId"),
            ann.saved("?ids=$showId,$unknown,$venueId,$placeId,$unsaved"),
        )
        assertEquals(listOf("place:$placeId"), ann.saved("?type=place&ids=$placeId,$unsaved&ids=$showId"))
        assertEquals(emptyList<String>(), ann.saved("?type=show&ids=$placeId"))
        ann.get("/me/saved?ids=$placeId").andExpect { jsonPath("$.next_cursor") { value(null) } }

        // Items the viewer can no longer see are left out here too.
        val hidden = friendsOnlyShow(host)
        ann.post("/friends/requests", """{"user_id":"${host.id}"}""")
        host.post("/friends/requests", """{"user_id":"${ann.id}"}""")
        ann.put("/me/saved/show/$hidden").andExpect { status { isNoContent() } }
        assertEquals(listOf("show:$hidden"), ann.saved("?ids=$hidden"))
        host.delete("/friends/${ann.id}")
        assertEquals(emptyList<String>(), ann.saved("?ids=$hidden"))

        val tooMany = List(201) { UUID.randomUUID() }.joinToString(",")
        for (query in listOf("ids=$tooMany", "ids=", "ids=nope", "ids=$placeId&limit=5", "ids=$placeId&cursor=x")) {
            ann.get("/me/saved?$query").andExpect {
                status { isBadRequest() }
                jsonPath("$.parameter") { value("ids") }
            }
        }
        ann.get("/me/saved?type=gear&ids=$placeId").andExpect { jsonPath("$.parameter") { value("type") } }
    }

    @Test
    fun `unknown types and items are rejected`() {
        val ann = login("ann")
        ann.put("/me/saved/gear/${UUID.randomUUID()}").andExpect {
            status { isBadRequest() }
            jsonPath("$.parameter") { value("type") }
        }
        ann.delete("/me/saved/gear/${UUID.randomUUID()}").andExpect { status { isBadRequest() } }
        ann.get("/me/saved?type=gear").andExpect {
            status { isBadRequest() }
            jsonPath("$.parameter") { value("type") }
        }
        for (type in listOf("show", "venue", "place")) {
            ann.put("/me/saved/$type/${UUID.randomUUID()}").andExpect { status { isNotFound() } }
        }
        // A venue id isn't a show.
        ann.put("/me/saved/show/${venue()}").andExpect { status { isNotFound() } }
        ann.get("/me/saved?cursor=nope").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `invisible shows can't be saved, and drop out of the list when they become invisible`() {
        val host = login("host")
        val ann = login("ann")
        val showId = friendsOnlyShow(host)

        ann.put("/me/saved/show/$showId").andExpect { status { isNotFound() } }

        ann.post("/friends/requests", """{"user_id":"${host.id}"}""")
        host.post("/friends/requests", """{"user_id":"${ann.id}"}""")
        ann.put("/me/saved/show/$showId").andExpect { status { isNoContent() } }
        assertEquals(listOf("show:$showId"), ann.saved())

        // Unfriended: still saved, but no longer listed.
        host.delete("/friends/${ann.id}").andExpect { status { isNoContent() } }
        assertEquals(emptyList<String>(), ann.saved())
        assertEquals(1, jdbc.sql("SELECT count(*) FROM saved_items").query(Int::class.java).single())

        // Flag off: user-created shows are invisible too.
        host.put("/me/saved/show/$showId").andExpect { status { isNoContent() } }
        assertEquals(listOf("show:$showId"), host.saved())
        flag(false)
        assertEquals(emptyList<String>(), host.saved())
        host.put("/me/saved/show/$showId").andExpect { status { isNotFound() } }

        // Deleted items drop out as well.
        val placeId = place()
        ann.put("/me/saved/place/$placeId").andExpect { status { isNoContent() } }
        jdbc.sql("DELETE FROM places WHERE id = :id").param("id", placeId).update()
        assertEquals(emptyList<String>(), ann.saved())
    }

    @Test
    fun `pages newest first, and a page with hidden items still leads on`() {
        val ann = login("ann")
        val host = login("host")
        val venueId = venue()
        val shows = (1..5).map { listedShow(venueId) }
        shows.forEach { ann.put("/me/saved/show/$it").andExpect { status { isNoContent() } } }
        val hidden = friendsOnlyShow(host)
        jdbc
            .sql("INSERT INTO saved_items (user_id, item_type, item_id, created_at) VALUES (:u, 'show', :id, now() - interval '1 day')")
            .param("u", ann.id)
            .param("id", hidden)
            .update()

        val seen = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = ann.get("/me/saved?limit=2" + (cursor?.let { "&cursor=$it" } ?: "")).json()
            assertTrue(page["items"].size() <= 2)
            seen += page["items"].toList().map { it["id"].asString() }
            cursor = page["next_cursor"]?.takeUnless { it.isNull }?.asString()
            pages++
        } while (cursor != null)
        assertEquals(shows.reversed().map { it.toString() }, seen)
        assertEquals(3, pages)
        ann.get("/me/saved?limit=0").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `sign-in is required`() {
        mockMvc.get("/me/saved").andExpect { status { isUnauthorized() } }
        mockMvc
            .put("/me/saved/show/${UUID.randomUUID()}") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            }.andExpect { status { isUnauthorized() } }
    }
}
