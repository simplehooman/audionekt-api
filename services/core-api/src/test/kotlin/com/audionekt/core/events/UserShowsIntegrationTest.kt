package com.audionekt.core.events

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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
class UserShowsIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    private val start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.SECONDS)

    // Logan Square, Chicago.
    private val home = 41.9231 to -87.7093

    @BeforeEach
    fun setUp() {
        flag(true)
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE shows, venues CASCADE").update()
    }

    @AfterEach
    fun resetFlag() = flag(false)

    private fun flag(on: Boolean) {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(on))
    }

    private fun login(handle: String): Cookie {
        val response =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"$handle"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
        val value = response.getHeaders("Set-Cookie").first { it.startsWith("AUDIONEKT_SESSION=") }
        return Cookie("AUDIONEKT_SESSION", value.substringAfter("=").substringBefore(";"))
    }

    private fun venue(): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'Empty Bottle', ST_SetSRID(ST_MakePoint(-87.6865, 41.9002), 4326)::geography, id, 'ticketmaster', 'tm-1'
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).query(UUID::class.java)
            .single()

    private fun Cookie.send(
        method: String,
        path: String,
        body: String? = null,
    ): ResultActionsDsl {
        val cookie = this
        val build: org.springframework.test.web.servlet.MockHttpServletRequestDsl.() -> Unit = {
            cookie(cookie)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            if (body != null) {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }
        }
        return when (method) {
            "POST" -> mockMvc.post(path, dsl = build)
            "PATCH" -> mockMvc.patch(path, dsl = build)
            else -> mockMvc.get(path, dsl = build)
        }
    }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)

    private fun privateShow(
        lat: Double = home.first,
        lng: Double = home.second,
        extra: String = "",
    ) = """{"name":"Basement show","starts_at":"$start","location":{"lat":$lat,"lng":$lng},"waiver_version":"v1"$extra}"""

    private fun distanceM(
        a: JsonNode,
        b: JsonNode,
    ): Double =
        jdbc
            .sql(
                "SELECT ST_Distance(ST_SetSRID(ST_MakePoint(:alng, :alat), 4326)::geography, " +
                    "ST_SetSRID(ST_MakePoint(:blng, :blat), 4326)::geography)",
            ).param("alat", a["lat"].asDouble())
            .param("alng", a["lng"].asDouble())
            .param("blat", b["lat"].asDouble())
            .param("blng", b["lng"].asDouble())
            .query(Double::class.java)
            .single()

    @Test
    fun `a show at a known venue uses the venue and stays out of public reads`() {
        val host = login("host")
        val venueId = venue()
        val created =
            host
                .send("POST", "/shows", """{"name":"Matinee","starts_at":"$start","venue_id":"$venueId","performers":["Ann"]}""")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.venue.id") { value(venueId.toString()) }
                    jsonPath("$.venue.name") { value("Empty Bottle") }
                    jsonPath("$.location_exact") { value(null) }
                    jsonPath("$.location_public") { value(null) }
                    jsonPath("$.timezone") { value("America/Chicago") }
                    jsonPath("$.status") { value("scheduled") }
                    jsonPath("$.visibility") { value("public") }
                    jsonPath("$.reveal_exact_to") { value("nobody") }
                    jsonPath("$.waiver_version") { value(null) }
                    jsonPath("$.performers[0]") { value("Ann") }
                }.json()
        val id = created["id"].asString()

        mockMvc.get("/shows/$id").andExpect {
            status { isOk() }
            jsonPath("$.location.lat") { value(41.9002) }
            jsonPath("$.location_precision") { value("exact") }
            jsonPath("$.venue.id") { value(venueId.toString()) }
            jsonPath("$.host_user_id") { value(created["host_user_id"].asString()) }
        }
        mockMvc.get("/venues/$venueId/shows").andExpect { jsonPath("$.items.length()") { value(1) } }
        // Venue lists and tiles count listed shows only.
        mockMvc.get("/venues?has_upcoming_shows=true").andExpect { jsonPath("$.items.length()") { value(0) } }

        flag(false)
        mockMvc.get("/shows/$id").andExpect { status { isNotFound() } }
        mockMvc.get("/shows?ids=$id").andExpect { jsonPath("$.items.length()") { value(0) } }
        mockMvc.get("/venues/$venueId/shows").andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    @Test
    fun `me shows lists what I host, cancelled included, newest first`() {
        val host = login("host")
        val other = login("other")
        val ids =
            (0..2).map {
                host
                    .send("POST", "/shows", privateShow().replace("$start", "${start.plusDays(it.toLong())}"))
                    .json()["id"]
                    .asString()
            }
        other.send("POST", "/shows", privateShow())
        host.send("POST", "/shows/${ids[0]}/cancel")

        val first = host.send("GET", "/me/shows?limit=2").json()
        assertEquals(listOf(ids[2], ids[1]), first["items"].toList().map { it["id"].asString() })
        assertTrue(first["items"][0]["location_exact"].isObject)
        val second = host.send("GET", "/me/shows?limit=2&cursor=${first["next_cursor"].asString()}").json()
        assertEquals(listOf(ids[0]), second["items"].toList().map { it["id"].asString() })
        assertEquals("cancelled", second["items"][0]["status"].asString())
        assertTrue(second["next_cursor"].isNull)

        mockMvc.get("/me/shows").andExpect { status { isUnauthorized() } }
        flag(false)
        host.send("GET", "/me/shows").andExpect { status { isNotFound() } }
    }

    @Test
    fun `a private-location show needs the waiver and gets a jittered public point`() {
        val host = login("host")
        host.send("POST", "/shows", privateShow().replace(""","waiver_version":"v1"""", "")).andExpect {
            status { isBadRequest() }
            jsonPath("$.field") { value("waiver_version") }
        }
        host.send("POST", "/shows", privateShow().replace("\"v1\"", "\"v0\"")).andExpect { status { isBadRequest() } }

        val created =
            host
                .send("POST", "/shows", privateShow(extra = ""","visibility":"friends","reveal_exact_to":"friends""""))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.venue") { value(null) }
                    jsonPath("$.location_exact.lat") { value(home.first) }
                    jsonPath("$.location_exact.lng") { value(home.second) }
                    jsonPath("$.waiver_version") { value("v1") }
                    jsonPath("$.visibility") { value("friends") }
                    jsonPath("$.reveal_exact_to") { value("friends") }
                }.json()
        assertTrue(created["waiver_accepted_at"].isString)
        val d = distanceM(created["location_exact"], created["location_public"])
        assertTrue(d in 199.0..401.0, "jitter $d m")
    }

    @Test
    fun `the jitter distance stays in range and the direction varies`() {
        val host = login("host")
        val shows = (1..25).map { host.send("POST", "/shows", privateShow()).andExpect { status { isCreated() } }.json() }
        val distances = shows.map { distanceM(it["location_exact"], it["location_public"]) }
        assertTrue(distances.all { it in 199.0..401.0 }, "distances $distances")
        assertTrue(shows.map { it["location_public"].toString() }.toSet().size == shows.size)
        assertTrue(distances.max() - distances.min() > 20, "distances should vary: $distances")
    }

    @Test
    fun `small moves keep the public point and big ones regenerate it`() {
        val host = login("host")
        val created = host.send("POST", "/shows", privateShow()).json()
        val id = created["id"].asString()
        val public = created["location_public"]

        // About 30 m north.
        val small =
            host
                .send("PATCH", "/shows/$id", """{"location":{"lat":${home.first + 0.00027},"lng":${home.second}}}""")
                .andExpect { status { isOk() } }
                .json()
        assertEquals(public, small["location_public"])
        assertEquals(home.first + 0.00027, small["location_exact"]["lat"].asDouble())

        // Editing anything else keeps it too.
        assertEquals(public, host.send("PATCH", "/shows/$id", """{"name":"Renamed"}""").json()["location_public"])

        // About 110 m further north.
        val big =
            host
                .send("PATCH", "/shows/$id", """{"location":{"lat":${home.first + 0.00127},"lng":${home.second}}}""")
                .json()
        assertNotEquals(public, big["location_public"])
        val d = distanceM(big["location_exact"], big["location_public"])
        assertTrue(d in 199.0..401.0, "jitter $d m")
    }

    @Test
    fun `only the host can edit or cancel`() {
        val host = login("host")
        val other = login("other")
        val id = host.send("POST", "/shows", privateShow()).json()["id"].asString()

        other.send("PATCH", "/shows/$id", """{"name":"Mine now"}""").andExpect { status { isNotFound() } }
        other.send("POST", "/shows/$id/cancel").andExpect { status { isNotFound() } }

        val ticketmaster =
            jdbc
                .sql(
                    """
                    INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, source, source_id)
                    VALUES (:venue, 'TM', :start, :date, 'America/Chicago', 'ticketmaster', 'tm-show') RETURNING id
                    """,
                ).param("venue", venue())
                .param("start", start)
                .param("date", start.toLocalDate())
                .query(UUID::class.java)
                .single()
        host.send("PATCH", "/shows/$ticketmaster", """{"name":"Hijack"}""").andExpect { status { isNotFound() } }

        host
            .send("PATCH", "/shows/$id", """{"description":"Bring earplugs","ends_at":"${start.plusHours(3)}"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.description") { value("Bring earplugs") }
            }
        host.send("PATCH", "/shows/$id", """{"description":null}""").andExpect { jsonPath("$.description") { value(null) } }

        host.send("POST", "/shows/$id/cancel").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("cancelled") }
        }
        host.send("POST", "/shows/$id/cancel").andExpect { status { isOk() } }
        host.send("PATCH", "/shows/$id", """{"name":"Back on"}""").andExpect { status { isConflict() } }
    }

    @Test
    fun `everything is 404 with the flag off`() {
        val host = login("host")
        val id = host.send("POST", "/shows", privateShow()).json()["id"].asString()
        host.send("GET", "/shows/waiver").andExpect {
            status { isOk() }
            jsonPath("$.version") { value("v1") }
        }

        flag(false)
        host.send("POST", "/shows", privateShow()).andExpect { status { isNotFound() } }
        host.send("PATCH", "/shows/$id", """{"name":"x"}""").andExpect { status { isNotFound() } }
        host.send("POST", "/shows/$id/cancel").andExpect { status { isNotFound() } }
        host.send("GET", "/shows/waiver").andExpect { status { isNotFound() } }
        mockMvc.get("/shows/waiver").andExpect { status { isNotFound() } }
    }

    @Test
    fun `the schema rejects inconsistent shows`() {
        val venueId = venue()
        val host = jdbc.sql("INSERT INTO users (handle, display_name) VALUES ('h', 'H') RETURNING id").query(UUID::class.java).single()
        val point = "ST_SetSRID(ST_MakePoint(-87.7, 41.9), 4326)::geography"
        val bad =
            listOf(
                // Ticketmaster show without a venue.
                "source_id, source) VALUES (NULL, NULL, NULL, NULL, NULL, NULL, 'x', 'ticketmaster'",
                // User show without a host.
                "source_id, source) VALUES (:venue, NULL, NULL, NULL, NULL, NULL, NULL, 'user'",
                // User show with neither a venue nor a location.
                "source_id, source) VALUES (NULL, :host, NULL, NULL, NULL, NULL, NULL, 'user'",
                // User show with both.
                "source_id, source) VALUES (:venue, :host, $point, $point, 'v1', now(), NULL, 'user'",
                // Only one of the two points.
                "source_id, source) VALUES (NULL, :host, $point, NULL, 'v1', now(), NULL, 'user'",
                // Private location without a waiver.
                "source_id, source) VALUES (NULL, :host, $point, $point, NULL, NULL, NULL, 'user'",
            )
        for (values in bad) {
            val sql =
                "INSERT INTO shows (name, starts_at, local_date, timezone, venue_id, host_user_id, location_exact, " +
                    "location_public, waiver_version, waiver_accepted_at, " +
                    values.replace("VALUES (", "VALUES ('x', now(), current_date, 'UTC', ") + ")"
            val result =
                runCatching {
                    jdbc
                        .sql(sql)
                        .param("venue", venueId)
                        .param("host", host)
                        .update()
                }
            val message = generateSequence(result.exceptionOrNull()) { it.cause }.joinToString { it.message.orEmpty() }
            assertTrue("violates check constraint" in message || "violates not-null constraint" in message, "$values: $message")
        }
        jdbc
            .sql(
                "INSERT INTO shows (name, starts_at, local_date, timezone, host_user_id, location_exact, location_public, " +
                    "waiver_version, waiver_accepted_at, source) VALUES ('x', now(), current_date, 'UTC', :host, $point, $point, " +
                    "'v1', now(), 'user')",
            ).param("host", host)
            .update()
    }

    @Test
    fun `sign-in is required`() {
        mockMvc
            .post("/shows") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = privateShow()
            }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `validation`() {
        val host = login("host")
        val venueId = venue()
        val cases =
            mapOf(
                """{"starts_at":"$start","venue_id":"$venueId"}""" to "name",
                """{"name":"x","venue_id":"$venueId"}""" to "starts_at",
                """{"name":"x","starts_at":"${start.minusDays(10)}","venue_id":"$venueId"}""" to "starts_at",
                """{"name":"x","starts_at":"$start","ends_at":"${start.minusHours(1)}","venue_id":"$venueId"}""" to "ends_at",
                """{"name":"x","starts_at":"$start"}""" to "location",
                privateShow(extra = ""","venue_id":"$venueId"""") to "location",
                privateShow(lat = 40.7128, lng = -74.0060) to "location",
                privateShow(lat = 91.0) to "location",
                """{"name":"x","starts_at":"$start","venue_id":"${UUID.randomUUID()}"}""" to "venue_id",
                privateShow(extra = ""","name":"${"a".repeat(121)}"""") to "name",
                privateShow(extra = ""","description":"${"a".repeat(2001)}"""") to "description",
                privateShow(extra = ""","visibility":"secret"""") to "visibility",
                privateShow(extra = ""","reveal_exact_to":"strangers"""") to "reveal_exact_to",
                privateShow(extra = ""","ticket_url":"http://example.com"""") to "ticket_url",
                privateShow(extra = ""","performers":[""]""") to "performers",
                privateShow(extra = ""","genre":"${"g".repeat(31)}"""") to "genre",
            )
        for ((body, field) in cases) {
            host.send("POST", "/shows", body).andExpect {
                status { isBadRequest() }
                jsonPath("$.field") { value(field) }
            }
        }

        val id = host.send("POST", "/shows", """{"name":"x","starts_at":"$start","venue_id":"$venueId"}""").json()["id"].asString()
        host.send("PATCH", "/shows/$id", """{"location":{"lat":${home.first},"lng":${home.second}}}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.field") { value("waiver_version") }
        }
        host
            .send("PATCH", "/shows/$id", """{"location":{"lat":${home.first},"lng":${home.second}},"waiver_version":"v1"}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.venue") { value(null) }
                jsonPath("$.waiver_version") { value("v1") }
            }
        host.send("PATCH", "/shows/$id", """{"venue_id":"$venueId"}""").andExpect {
            status { isOk() }
            jsonPath("$.venue.id") { value(venueId.toString()) }
            jsonPath("$.location_exact") { value(null) }
            jsonPath("$.location_public") { value(null) }
        }
        host.send("PATCH", "/shows/$id", """{"ends_at":"${start.minusHours(1)}"}""").andExpect { status { isBadRequest() } }
    }
}
