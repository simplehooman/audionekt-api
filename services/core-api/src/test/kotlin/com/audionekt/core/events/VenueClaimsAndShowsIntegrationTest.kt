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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Integration tests for venue claims, moderation, manager edits, verified venue shows, and venue tiles. */
@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
class VenueClaimsAndShowsIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    private val start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.SECONDS)

    @BeforeEach
    fun setUp() {
        setFlags(diyShows = false, venueShows = false)
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE shows, venues CASCADE").update()
    }

    @AfterEach
    fun resetFlags() = setFlags(diyShows = false, venueShows = false)

    private fun setFlags(
        diyShows: Boolean,
        venueShows: Boolean,
    ) {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(diyShows))
        testData.update(testData.flag(Flag.VENUE_SHOWS.key).booleanFlag().variationForAll(venueShows))
    }

    private fun login(
        handle: String,
        admin: Boolean = false,
    ): Cookie {
        val response =
            mockMvc
                .post("/auth/dev-login") {
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"handle":"$handle"}"""
                }.andExpect { status { isOk() } }
                .andReturn()
                .response
        if (admin) {
            jdbc.sql("UPDATE users SET is_admin = true WHERE handle = :handle").param("handle", handle).update()
        }
        val value = response.getHeaders("Set-Cookie").first { it.startsWith("AUDIONEKT_SESSION=") }
        return Cookie("AUDIONEKT_SESSION", value.substringAfter("=").substringBefore(";"))
    }

    private fun insertVenue(
        name: String = "Empty Bottle",
        lng: Double = -87.6865,
        lat: Double = 41.9002,
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT :name, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, id, 'osm', :source_id
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("lng", lng)
            .param("lat", lat)
            .param("source_id", "node/${UUID.randomUUID()}")
            .query(UUID::class.java)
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

    @Test
    fun `venue claim lifecycle enforces one pending claim, moderation, rejection note, and manager assignment`() {
        val claimant = login("owner")
        val other = login("other")
        val admin = login("admin", admin = true)
        val venueId = insertVenue()

        val created =
            claimant
                .send("POST", "/venues/$venueId/claims", """{"evidence":"booking@emptybottle.com"}""")
                .andExpect { status { isCreated() } }
                .json()
        val firstClaimId = created["id"].asText()
        assertEquals("pending", created["status"].asText())
        assertEquals(venueId.toString(), created["venue_id"].asText())

        // One pending claim per user per venue.
        claimant
            .send("POST", "/venues/$venueId/claims", """{"evidence":"second attempt"}""")
            .andExpect { status { isConflict() } }

        // Non-admin cannot access pending queue or moderate.
        claimant.send("GET", "/venues/claims/pending").andExpect { status { isForbidden() } }
        claimant
            .send("POST", "/venues/claims/$firstClaimId/approve", """{}""")
            .andExpect { status { isForbidden() } }

        // Appears in claimant's list and admin pending queue.
        val mine = claimant.send("GET", "/me/venue-claims").andExpect { status { isOk() } }.json()
        assertEquals(1, mine["items"].size())
        val pending = admin.send("GET", "/venues/claims/pending").andExpect { status { isOk() } }.json()
        assertEquals(firstClaimId, pending["items"][0]["id"].asText())

        // Reject requires a note.
        admin
            .send("POST", "/venues/claims/$firstClaimId/reject", """{"note":"   "}""")
            .andExpect { status { isBadRequest() } }
        val rejected =
            admin
                .send("POST", "/venues/claims/$firstClaimId/reject", """{"note":"Need official domain email"}""")
                .andExpect { status { isOk() } }
                .json()
        assertEquals("rejected", rejected["status"].asText())
        assertEquals("Need official domain email", rejected["review_note"].asText())

        // After rejection, user can submit a new claim and admin can approve it.
        val second =
            claimant
                .send("POST", "/venues/$venueId/claims", """{"evidence":"Verified DNS TXT record"}""")
                .andExpect { status { isCreated() } }
                .json()
        val secondClaimId = second["id"].asText()
        val approved =
            admin
                .send("POST", "/venues/claims/$secondClaimId/approve", """{"note":"Verified"}""")
                .andExpect { status { isOk() } }
                .json()
        assertEquals("approved", approved["status"].asText())
        assertNotNull(approved["reviewed_at"].asText())

        // Reviewing an already-reviewed claim is 409; claiming a venue you already manage is 409.
        admin
            .send("POST", "/venues/claims/$secondClaimId/approve", """{}""")
            .andExpect { status { isConflict() } }
        claimant
            .send("POST", "/venues/$venueId/claims", """{"evidence":"again"}""")
            .andExpect { status { isConflict() } }

        // Venue now exposes claimed_at and is_managed_by_viewer per caller.
        val asManager = claimant.send("GET", "/venues/$venueId").andExpect { status { isOk() } }.json()
        assertFalse(asManager["claimed_at"].isNull)
        assertTrue(asManager["is_managed_by_viewer"].asBoolean())

        val asOther = other.send("GET", "/venues/$venueId").andExpect { status { isOk() } }.json()
        assertFalse(asOther["claimed_at"].isNull)
        assertFalse(asOther["is_managed_by_viewer"].asBoolean())
    }

    @Test
    fun `managers can patch description, website and address lines while name and location stay admin-only`() {
        val manager = login("mgr")
        val stranger = login("stranger")
        val admin = login("admin", admin = true)
        val venueId = insertVenue()

        val claimId =
            manager
                .send("POST", "/venues/$venueId/claims", """{"evidence":"I book shows here"}""")
                .andExpect { status { isCreated() } }
                .json()["id"]
                .asText()
        admin.send("POST", "/venues/claims/$claimId/approve", """{}""").andExpect { status { isOk() } }

        // Non-manager is forbidden.
        stranger
            .send("PATCH", "/venues/$venueId", """{"description":"Nope"}""")
            .andExpect { status { isForbidden() } }

        // Manager can update description, website, address lines.
        val updated =
            manager
                .send(
                    "PATCH",
                    "/venues/$venueId",
                    """
                    {
                      "description": "Legendary indie club in Ukrainian Village",
                      "website": "https://emptybottle.com",
                      "address_line1": "1035 N Western Ave",
                      "address_line2": "Back Room"
                    }
                    """,
                ).andExpect { status { isOk() } }
                .json()
        assertEquals("Legendary indie club in Ukrainian Village", updated["description"].asText())
        assertEquals("https://emptybottle.com", updated["url"].asText())
        assertEquals("1035 N Western Ave", updated["address"]["line1"].asText())
        assertEquals("Back Room", updated["address"]["line2"].asText())

        // Manager cannot change name or location.
        manager
            .send("PATCH", "/venues/$venueId", """{"name":"Renamed"}""")
            .andExpect { status { isForbidden() } }
        manager
            .send("PATCH", "/venues/$venueId", """{"location":{"lat":41.91,"lng":-87.69}}""")
            .andExpect { status { isForbidden() } }

        // Admin can change name and location.
        val adminUpdated =
            admin
                .send(
                    "PATCH",
                    "/venues/$venueId",
                    """{"name":"The Empty Bottle","location":{"lat":41.9005,"lng":-87.6868},"address_line2":null}""",
                ).andExpect { status { isOk() } }
                .json()
        assertEquals("The Empty Bottle", adminUpdated["name"].asText())
        assertTrue(adminUpdated["address"]["line2"].isNull)
        assertEquals(41.9005, adminUpdated["location"]["lat"].asDouble(), 0.0001)
    }

    @Test
    fun `verified venue shows require manager role and venue-shows flag, stay public, and hide when flag is off`() {
        val manager = login("mgr")
        val fan = login("fan")
        val admin = login("admin", admin = true)
        val venueId = insertVenue()

        val claimId =
            manager
                .send("POST", "/venues/$venueId/claims", """{"evidence":"venue owner"}""")
                .andExpect { status { isCreated() } }
                .json()["id"]
                .asText()
        admin.send("POST", "/venues/claims/$claimId/approve", """{}""").andExpect { status { isOk() } }

        // Flag off: manager cannot post verified venue show (404).
        setFlags(diyShows = true, venueShows = false)
        manager
            .send("POST", "/shows", """{"name":"Friday Night","starts_at":"$start","venue_id":"$venueId"}""")
            .andExpect { status { isNotFound() } }

        // venue-shows ON, diy-shows OFF: manager can post verified venue show; non-manager cannot (404).
        setFlags(diyShows = false, venueShows = true)
        fan
            .send("POST", "/shows", """{"name":"Fan show","starts_at":"$start","venue_id":"$venueId"}""")
            .andExpect { status { isNotFound() } }

        // Verified venue shows must be public.
        manager
            .send(
                "POST",
                "/shows",
                """{"name":"Secret","starts_at":"$start","venue_id":"$venueId","visibility":"friends"}""",
            ).andExpect { status { isBadRequest() } }

        val show =
            manager
                .send("POST", "/shows", """{"name":"Friday Night","starts_at":"$start","venue_id":"$venueId"}""")
                .andExpect { status { isCreated() } }
                .json()
        val showId = show["id"].asText()
        assertTrue(show["is_verified_venue_show"].asBoolean())
        assertEquals("public", show["visibility"].asText())

        // Publicly readable even by anonymous viewers while diy-shows is OFF and venue-shows is ON.
        val publicShow = mockMvc.get("/shows/$showId").andExpect { status { isOk() } }.json()
        assertTrue(publicShow["is_verified_venue_show"].asBoolean())
        assertEquals("exact", publicShow["location_precision"].asText())

        val venueShows = mockMvc.get("/venues/$venueId/shows").andExpect { status { isOk() } }.json()
        assertEquals(1, venueShows["items"].size())
        assertTrue(venueShows["items"][0]["is_verified_venue_show"].asBoolean())

        val venuesWithShows = mockMvc.get("/venues?has_upcoming_shows=true").andExpect { status { isOk() } }.json()
        assertEquals(1, venuesWithShows["items"].size())

        val myShows = manager.send("GET", "/me/shows").andExpect { status { isOk() } }.json()
        assertEquals(1, myShows["items"].size())

        // Manager can edit their verified venue show with venue-shows ON and diy-shows OFF.
        val edited =
            manager
                .send("PATCH", "/shows/$showId", """{"name":"Friday Night Live"}""")
                .andExpect { status { isOk() } }
                .json()
        assertEquals("Friday Night Live", edited["name"].asText())
        assertTrue(edited["is_verified_venue_show"].asBoolean())

        // With diy-shows ON, a non-manager posting at the same venue gets is_verified_venue_show = false.
        setFlags(diyShows = true, venueShows = true)
        val fanShow =
            fan
                .send("POST", "/shows", """{"name":"Open Mic","starts_at":"$start","venue_id":"$venueId"}""")
                .andExpect { status { isCreated() } }
                .json()
        assertFalse(fanShow["is_verified_venue_show"].asBoolean())

        // Turning venue-shows OFF hides the verified venue show everywhere (even with diy-shows ON).
        setFlags(diyShows = true, venueShows = false)
        mockMvc.get("/shows/$showId").andExpect { status { isNotFound() } }
        val whenOff = mockMvc.get("/venues/$venueId/shows").andExpect { status { isOk() } }.json()
        assertEquals(1, whenOff["items"].size())
        assertEquals(fanShow["id"].asText(), whenOff["items"][0]["id"].asText())
        val venuesWhenOff = mockMvc.get("/venues?has_upcoming_shows=true").andExpect { status { isOk() } }.json()
        assertEquals(0, venuesWhenOff["items"].size())
    }

    @Test
    fun `tiles venues counts verified venue shows and excludes unverified user shows`() {
        val manager = login("mgr")
        val fan = login("fan")
        val admin = login("admin", admin = true)
        val verifiedVenue = insertVenue("Verified Club", lng = -87.6865, lat = 41.9002)
        val unverifiedVenue = insertVenue("Unverified Club", lng = -87.6865, lat = 41.9002)

        val claimId =
            manager
                .send("POST", "/venues/$verifiedVenue/claims", """{"evidence":"owner"}""")
                .andExpect { status { isCreated() } }
                .json()["id"]
                .asText()
        admin.send("POST", "/venues/claims/$claimId/approve", """{}""").andExpect { status { isOk() } }

        setFlags(diyShows = true, venueShows = true)

        // Fan posts an unverified show at unverifiedVenue -> should NOT appear in tiles.venues (has_shows=true).
        fan
            .send("POST", "/shows", """{"name":"DIY Gig","starts_at":"$start","venue_id":"$unverifiedVenue"}""")
            .andExpect { status { isCreated() } }

        // Tile at z=12 covering (-87.6865, 41.9002) -> x=1050, y=1522.
        val tileBefore =
            jdbc
                .sql("SELECT tiles.venues(12, 1050, 1522, '{\"has_shows\": true}'::json)")
                .query(ByteArray::class.java)
                .single()
        assertEquals(0, tileBefore.size, "unverified user show must stay out of tiles.venues")

        // Manager posts a verified venue show at verifiedVenue -> MUST appear in tiles.venues!
        manager
            .send("POST", "/shows", """{"name":"Official Gig","starts_at":"$start","venue_id":"$verifiedVenue"}""")
            .andExpect { status { isCreated() } }

        val tileAfter =
            jdbc
                .sql("SELECT tiles.venues(12, 1050, 1522, '{\"has_shows\": true}'::json)")
                .query(ByteArray::class.java)
                .single()
        assertTrue(tileAfter.isNotEmpty(), "verified venue show must be counted in tiles.venues")
        val tileText = String(tileAfter, Charsets.ISO_8859_1)
        assertTrue(tileText.contains("Verified Club"))
        assertFalse(tileText.contains("Unverified Club"))
    }
}
