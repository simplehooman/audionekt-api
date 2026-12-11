package com.audionekt.core.places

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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@TestPropertySource(properties = ["audionekt.auth.dev-login=true", "audionekt.auth.admin-identities=dev:admin"])
class PlaceContributionsIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    private class User(
        val id: UUID,
        val sessionCookie: Cookie,
    )

    @BeforeEach
    fun setUp() {
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE place_submissions, place_claims, place_managers, place_sources, places").update()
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

    private fun User.post(
        path: String,
        body: String? = null,
    ): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.post(path) {
            cookie(c)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            body?.let {
                contentType = MediaType.APPLICATION_JSON
                content = it
            }
        }
    }

    private fun User.patch(
        path: String,
        body: String,
    ): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.patch(path) {
            cookie(c)
            header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }
    }

    private fun User.get(path: String): ResultActionsDsl {
        val c = sessionCookie
        return mockMvc.get(path) { cookie(c) }
    }

    private fun ResultActionsDsl.json(): JsonNode = objectMapper.readTree(andReturn().response.contentAsString)

    private fun JsonNode.id(): UUID = UUID.fromString(this["id"].asString())

    private fun existingPlace(
        name: String = "Electrical Audio",
        category: String = "recording_studio",
        lat: Double = 41.9314,
        lng: Double = -87.7040,
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO places (name, category, location, metro_id)
                SELECT :name, :category, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, id
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("category", category)
            .param("lng", lng)
            .param("lat", lat)
            .query(UUID::class.java)
            .single()

    private fun submission(
        name: String = "Shirk Studios",
        category: String = "recording_studio",
        lat: Double = 41.9100,
        lng: Double = -87.6800,
        extra: String = "",
    ) = """{"name":"$name","category":"$category","location":{"lat":$lat,"lng":$lng},"commercial_or_public":true$extra}"""

    @Test
    fun `submit, approve, claim, approve and edit as manager`() {
        val ann = login("ann")
        val admin = login("admin")

        val submitted =
            ann
                .post(
                    "/places/submissions",
                    submission(
                        extra =
                            ""","description":"Tape and Pro Tools","address":{"line1":"1 Test St","city":"Chicago"},""" +
                                """"website":"https://shirk.example"""",
                    ),
                ).andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("pending") }
                    jsonPath("$.metro") { value("chicago") }
                    jsonPath("$.submitter_id") { value(ann.id.toString()) }
                }.json()
        val submissionId = submitted.id()
        ann.get("/me/submissions").andExpect { jsonPath("$.items[0].id") { value(submissionId.toString()) } }

        // Not on the map until approved.
        mockMvc.get("/places").andExpect { jsonPath("$.items.length()") { value(0) } }
        admin.get("/places/submissions/pending").andExpect { jsonPath("$.items[0].id") { value(submissionId.toString()) } }

        val approved =
            admin
                .post("/places/submissions/$submissionId/approve", """{"note":"welcome"}""")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("approved") }
                    jsonPath("$.review_note") { value("welcome") }
                    jsonPath("$.reviewed_at") { isString() }
                }.json()
        val placeId = UUID.fromString(approved["place_id"].asString())
        admin.post("/places/submissions/$submissionId/approve").andExpect { status { isConflict() } }
        admin.get("/places/submissions/pending").andExpect { jsonPath("$.items.length()") { value(0) } }

        mockMvc.get("/places/$placeId").andExpect {
            status { isOk() }
            jsonPath("$.name") { value("Shirk Studios") }
            jsonPath("$.description") { value("Tape and Pro Tools") }
            jsonPath("$.address.line1") { value("1 Test St") }
            jsonPath("$.sources[0].source") { value("user") }
            jsonPath("$.sources[0].source_id") { value(submissionId.toString()) }
            jsonPath("$.claimed_at") { doesNotExist() }
        }

        val bob = login("bob")
        bob.patch("/places/$placeId", """{"description":"mine"}""").andExpect { status { isForbidden() } }

        val claimId =
            bob
                .post("/places/$placeId/claims", """{"evidence":"I'm the owner, bob@shirk.example"}""")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("pending") }
                    jsonPath("$.place_name") { value("Shirk Studios") }
                }.json()
                .id()
        bob.post("/places/$placeId/claims", """{"evidence":"again"}""").andExpect { status { isConflict() } }
        bob.get("/me/claims").andExpect { jsonPath("$.items[0].id") { value(claimId.toString()) } }
        admin.get("/places/claims/pending").andExpect { jsonPath("$.items[0].id") { value(claimId.toString()) } }

        admin.post("/places/claims/$claimId/approve").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("approved") }
        }
        mockMvc.get("/places/$placeId").andExpect { jsonPath("$.claimed_at") { isString() } }
        bob.post("/places/$placeId/claims", """{"evidence":"more"}""").andExpect { status { isConflict() } }

        bob
            .patch(
                "/places/$placeId",
                """{"description":"Analog studio","website":"https://shirk.example/new","phone":"+1 312 555 0100","address_line1":"2 Test St","address_line2":null}""",
            ).andExpect {
                status { isOk() }
                jsonPath("$.description") { value("Analog studio") }
                jsonPath("$.website") { value("https://shirk.example/new") }
                jsonPath("$.phone") { value("+1 312 555 0100") }
                jsonPath("$.address.line1") { value("2 Test St") }
                jsonPath("$.name") { value("Shirk Studios") }
            }
        bob.patch("/places/$placeId", """{"description":null}""").andExpect { jsonPath("$.description") { doesNotExist() } }
        bob.patch("/places/$placeId", """{"website":"http://insecure.example"}""").andExpect { status { isBadRequest() } }
        for (field in listOf(""""name":"Renamed"""", """"category":"record_store"""", """"location":{"lat":41.9,"lng":-87.7}""")) {
            bob.patch("/places/$placeId", "{$field}").andExpect { status { isForbidden() } }
        }

        // Admins may change everything.
        admin
            .patch(
                "/places/$placeId",
                """{"name":"Shirk","category":"rehearsal_space","location":{"lat":41.92,"lng":-87.69}}""",
            ).andExpect {
                status { isOk() }
                jsonPath("$.name") { value("Shirk") }
                jsonPath("$.category") { value("rehearsal_space") }
                jsonPath("$.location.lat") { value(41.92) }
            }
        admin.patch("/places/$placeId", """{"location":{"lat":10.0,"lng":10.0}}""").andExpect { status { isBadRequest() } }
        admin.patch("/places/${UUID.randomUUID()}", """{"description":"x"}""").andExpect { status { isNotFound() } }
    }

    @Test
    fun `likely duplicates are rejected with a pointer to the existing place`() {
        val ann = login("ann")
        val existing = existingPlace()

        // Same category, ~30 m away, similar name.
        ann
            .post("/places/submissions", submission(name = "Electrical Audio Studio", lat = 41.9316, lng = -87.7042))
            .andExpect {
                status { isConflict() }
                jsonPath("$.existing_place_id") { value(existing.toString()) }
            }
        // Different category, far away, or a different name: fine.
        ann
            .post(
                "/places/submissions",
                submission(name = "Electrical Audio", category = "record_store", lat = 41.9316, lng = -87.7042),
            ).andExpect {
                status { isCreated() }
            }
        ann
            .post(
                "/places/submissions",
                submission(name = "Electrical Audio", lat = 41.9400, lng = -87.7040),
            ).andExpect { status { isCreated() } }
        ann.post("/places/submissions", submission(name = "Gravel Pit", lat = 41.9316, lng = -87.7042)).andExpect { status { isCreated() } }

        // A place that appears between submitting and approving blocks approval.
        val admin = login("admin")
        val pending = ann.post("/places/submissions", submission(name = "Shirk Studios")).json().id()
        val later = existingPlace(name = "Shirk Studios", lat = 41.9101, lng = -87.6801)
        admin.post("/places/submissions/$pending/approve").andExpect {
            status { isConflict() }
            jsonPath("$.existing_place_id") { value(later.toString()) }
        }
        admin
            .post(
                "/places/submissions/$pending/reject",
                """{"note":"already listed"}""",
            ).andExpect { jsonPath("$.status") { value("rejected") } }
        ann.get("/me/submissions").andExpect { jsonPath("$.items[0].review_note") { value("already listed") } }
    }

    @Test
    fun `likely duplicates of pending submissions are rejected with a pointer to the submission`() {
        val ann = login("ann")
        val bob = login("bob")
        val admin = login("admin")
        val first = ann.post("/places/submissions", submission(name = "Shirk Studios")).json().id()

        // Anyone's identical or near-identical pending submission (same category, ~30 m, similar name) is a 409.
        for (user in listOf(ann, bob)) {
            user
                .post("/places/submissions", submission(name = "Shirk Studio", lat = 41.9103, lng = -87.6798))
                .andExpect {
                    status { isConflict() }
                    jsonPath("$.title") { value("Likely duplicate") }
                    jsonPath("$.existing_submission_id") { value(first.toString()) }
                    jsonPath("$.existing_place_id") { doesNotExist() }
                }
        }
        // Different category, far away, or a different name: fine.
        bob.post("/places/submissions", submission(name = "Shirk Studios", category = "record_store")).andExpect { status { isCreated() } }
        bob
            .post(
                "/places/submissions",
                submission(name = "Shirk Studios", lat = 41.9200, lng = -87.6800),
            ).andExpect { status { isCreated() } }
        bob.post("/places/submissions", submission(name = "Gravel Pit")).andExpect { status { isCreated() } }

        // Once the first is rejected, the place can be submitted again.
        admin.post("/places/submissions/$first/reject", """{"note":"wrong spot"}""").andExpect { status { isOk() } }
        val second =
            bob
                .post("/places/submissions", submission(name = "Shirk Studios"))
                .andExpect { status { isCreated() } }
                .json()
                .id()
        // Once approved, the place itself is the duplicate.
        val place = admin.post("/places/submissions/$second/approve").json()["place_id"].asString()
        ann.post("/places/submissions", submission(name = "Shirk Studios")).andExpect {
            status { isConflict() }
            jsonPath("$.existing_place_id") { value(place) }
            jsonPath("$.existing_submission_id") { doesNotExist() }
        }
    }

    @Test
    fun `concurrent identical submissions create one pending submission`() {
        val users = (1..4).map { login("racer$it") }
        val pool = Executors.newFixedThreadPool(users.size)
        val start = CountDownLatch(1)
        try {
            val statuses =
                users
                    .map { user ->
                        pool.submit<Int> {
                            start.await()
                            user
                                .post("/places/submissions", submission(name = "Race Studios"))
                                .andReturn()
                                .response.status
                        }
                    }.also { start.countDown() }
                    .map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(listOf(201, 409, 409, 409), statuses.sorted())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `submissions are validated, homes included`() {
        val ann = login("ann")
        val bad =
            mapOf(
                """{"name":"Basement","category":"recording_studio","location":{"lat":41.91,"lng":-87.68}}""" to "commercial_or_public",
                submission(name = "Basement").replace("true", "false") to
                    "commercial_or_public",
                submission(name = " ") to "name",
                submission(name = "x".repeat(121)) to "name",
                submission(category = "bar") to "category",
                """{"name":"A","category":"record_store","commercial_or_public":true}""" to "location",
                submission(lat = 10.0, lng = 10.0) to "location",
                submission(lat = 91.0) to "location",
                submission(extra = ""","website":"ftp://x.example"""") to "website",
                submission(extra = ""","phone":"${"1".repeat(41)}"""") to "phone",
                submission(extra = ""","description":"${"d".repeat(2001)}"""") to "description",
                submission(extra = ""","address":{"city":"${"c".repeat(201)}"}""") to "address.city",
            )
        for ((body, field) in bad) {
            ann.post("/places/submissions", body).andExpect {
                status { isBadRequest() }
                jsonPath("$.field") { value(field) }
            }
        }
        assertEquals(0, jdbc.sql("SELECT count(*) FROM place_submissions").query(Int::class.java).single())
    }

    @Test
    fun `moderation is admin only`() {
        val ann = login("ann")
        val submissionId = ann.post("/places/submissions", submission()).json().id()
        val placeId = existingPlace()
        val claimId = ann.post("/places/$placeId/claims", """{"evidence":"I run it"}""").json().id()

        for (path in listOf("/places/submissions/pending", "/places/claims/pending")) {
            ann.get(path).andExpect { status { isForbidden() } }
            mockMvc.get(path).andExpect { status { isUnauthorized() } }
        }
        for (path in listOf("/places/submissions/$submissionId", "/places/claims/$claimId")) {
            ann.post("$path/approve").andExpect { status { isForbidden() } }
            ann.post("$path/reject", """{"note":"no"}""").andExpect { status { isForbidden() } }
        }

        val admin = login("admin")
        admin.post("/places/claims/$claimId/reject", "{}").andExpect {
            status { isBadRequest() }
            jsonPath("$.field") { value("note") }
        }
        admin.post("/places/claims/$claimId/reject", """{"note":"no proof"}""").andExpect { jsonPath("$.status") { value("rejected") } }
        admin.post("/places/claims/$claimId/approve").andExpect { status { isConflict() } }
        admin.post("/places/submissions/${UUID.randomUUID()}/approve").andExpect { status { isNotFound() } }
        admin.post("/places/claims/${UUID.randomUUID()}/approve").andExpect { status { isNotFound() } }
        assertEquals(0, jdbc.sql("SELECT count(*) FROM place_managers").query(Int::class.java).single())

        // A rejected claim doesn't block a new one.
        ann.post("/places/$placeId/claims", """{"evidence":"here's proof"}""").andExpect { status { isCreated() } }
        ann.post("/places/${UUID.randomUUID()}/claims", """{"evidence":"x"}""").andExpect { status { isNotFound() } }
        ann.post("/places/$placeId/claims", """{"evidence":" "}""").andExpect { status { isBadRequest() } }
        ann.patch("/places/$placeId", """{"description":"x"}""").andExpect { status { isForbidden() } }
        mockMvc
            .post("/places/submissions") {
                header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                contentType = MediaType.APPLICATION_JSON
                content = submission()
            }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `my lists page newest first and stay private`() {
        val ann = login("ann")
        val ids = (1..3).map { ann.post("/places/submissions", submission(name = "Studio $it", lat = 41.90 + it * 0.01)).json().id() }
        val first = ann.get("/me/submissions?limit=2").json()
        assertEquals(ids.reversed().take(2).map { it.toString() }, first["items"].toList().map { it["id"].asString() })
        val cursor = first["next_cursor"].asString()
        val second = ann.get("/me/submissions?limit=2&cursor=$cursor").json()
        assertEquals(listOf(ids.first().toString()), second["items"].toList().map { it["id"].asString() })
        assertTrue(second["next_cursor"].isNull)
        ann.get("/me/submissions?cursor=nope").andExpect { status { isBadRequest() } }

        val bob = login("bob")
        bob.get("/me/submissions").andExpect { jsonPath("$.items.length()") { value(0) } }
        bob.get("/me/claims").andExpect { jsonPath("$.items.length()") { value(0) } }
        mockMvc.get("/me/submissions").andExpect { status { isUnauthorized() } }
        assertNotNull(ids)
    }
}
