package com.audionekt.core.events

import com.audionekt.core.FeatureFlagsIntegrationTest
import com.audionekt.core.Flag
import com.audionekt.core.IntegrationTest
import com.audionekt.core.places.api.LatLng
import com.audionekt.core.users.internal.BffClientHeaderFilter
import com.launchdarkly.sdk.server.integrations.TestData
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Random shows, hosts and viewers: the exact point of a private-location show appears only
 * where ADR-0008 allows, in every show endpoint, filter and sort.
 */
@TestPropertySource(properties = ["audionekt.auth.dev-login=true"])
@Import(FeatureFlagsIntegrationTest.TestDataConfig::class)
class ShowPrivacyPropertyTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var objectMapper: ObjectMapper

    @Autowired
    lateinit var testData: TestData

    private val start = OffsetDateTime.now(ZoneOffset.UTC).plusDays(2).truncatedTo(ChronoUnit.SECONDS)

    // Logan Square, Chicago.
    private val home = LatLng(41.9231, -87.7093)

    private class Actor(
        val name: String,
        val id: UUID?,
        val cookie: Cookie?,
    )

    private data class Truth(
        val id: UUID,
        val hostId: UUID?,
        val venueId: UUID?,
        val venuePoint: LatLng?,
        val exact: LatLng?,
        val public: LatLng?,
        val visibility: String,
        val reveal: String,
    )

    private val friends = mutableSetOf<Set<UUID>>()
    private val blocks = mutableSetOf<Set<UUID>>()

    @AfterEach
    fun resetFlag() = flag(false)

    private fun flag(on: Boolean) {
        testData.update(testData.flag(Flag.DIY_SHOWS.key).booleanFlag().variationForAll(on))
    }

    private fun reset() {
        flag(true)
        friends.clear()
        blocks.clear()
        jdbc.sql("DELETE FROM spring_session").update()
        jdbc.sql("DELETE FROM users").update()
        jdbc.sql("TRUNCATE shows, venues CASCADE").update()
        jdbc.sql("DELETE FROM neighborhoods WHERE source = 'privacy-test'").update()
    }

    @Test
    fun `exact private points reach only the host and allowed viewers`() {
        var withheld = 0
        for (seed in 1..3) {
            reset()
            withheld += check(seed)
        }
        assertTrue(withheld > 0, "no probe hid an exact point that matched its filter")
    }

    /** Checks one random world; returns how often a filter correctly skipped a show whose hidden exact point matched it. */
    private fun check(seed: Int): Int {
        val random = Random(seed)
        val hosts = (0..2).map { login("host$it") }
        val stranger = login("stranger")
        val friend = login("friend")
        val blocked = login("blocked")
        val blocker = login("blocker")
        hosts.forEach { befriend(friend, it) }
        befriend(hosts[0], hosts[1])
        block(hosts[0], blocked)
        befriend(blocked, hosts[1])
        block(blocker, hosts[1])
        befriend(blocker, hosts[2])
        val viewers = listOf(Actor("anonymous", null, null), stranger, friend, blocked, blocker) + hosts

        val venues = (0..1).map { venue(it, LatLng(41.9002 + it * 0.01, -87.6865)) }
        venues.forEach { listedShow(it.first) }
        repeat(24) {
            val host = hosts[random.nextInt(hosts.size)]
            val fields =
                """"name":"Show $it","starts_at":"${start.plusHours(random.nextLong(200))}",""" +
                    """"visibility":"${listOf("public", "friends").random(random)}",""" +
                    """"reveal_exact_to":"${listOf("nobody", "friends", "everyone").random(random)}""""
            val place =
                if (random.nextInt(10) < 3) {
                    """"venue_id":"${venues.random(random).first}""""
                } else {
                    val lat = home.lat + random.nextDouble(-0.02, 0.02)
                    val lng = home.lng + random.nextDouble(-0.02, 0.02)
                    """"location":{"lat":$lat,"lng":$lng},"waiver_version":"v1""""
                }
            post(host, "/shows", "{$fields,$place}")
        }
        val truths = truths()
        val targets = truths.filter { it.exact != null }.shuffled(random).take(4)
        val probes =
            targets
                .mapIndexed { i, target ->
                    val p = target.exact!!
                    neighborhood("probe-$i", p)
                    listOf(
                        "near=${p.lat},${p.lng}&radius_m=150" to { point: LatLng -> distanceM(p, point) <= 150 },
                        "bbox=${p.lng - BOX},${p.lat - BOX},${p.lng + BOX},${p.lat + BOX}" to { point: LatLng -> inBox(p, point) },
                        "neighborhood=probe-$i" to { point: LatLng -> inBox(p, point) },
                    )
                }.flatten()

        var withheld = 0
        for (viewer in viewers) {
            val visible = truths.filter { visible(viewer, it) }
            val read = { path: String -> get(viewer, path, truths) }

            assertIds(visible, read("/shows?limit=200"), "$seed ${viewer.name} /shows")
            assertEquals(
                visible.map { it.id },
                read(
                    "/shows?ids=${truths.joinToString(",") { it.id.toString() }}",
                )["items"].toList().map { UUID.fromString(it["id"].asString()) },
            )
            for (truth in truths) {
                val response = getRaw(viewer, "/shows/${truth.id}", truths)
                assertEquals(if (truth in visible) 200 else 404, response.first, "$seed ${viewer.name} /shows/${truth.id}")
                if (response.first == 200) assertLocation(viewer, truth, response.second)
            }
            for ((venueId, _) in venues) {
                assertIds(visible.filter { it.venueId == venueId }, read("/venues/$venueId/shows?limit=200"), "venue shows")
            }

            for ((query, inside) in probes) {
                val expected = visible.filter { inside(expectedPoint(viewer, it)) }
                withheld += visible.count { it.exact != null && inside(it.exact) && it !in expected }
                assertIds(expected, read("/shows?$query&limit=200"), "$seed ${viewer.name} $query")
            }

            val byDistance = paged(viewer, "/shows?near=${home.lat},${home.lng}&radius_m=50000", truths)
            assertIds(visible, byDistance, "$seed ${viewer.name} near")
            val distances = byDistance.map { it["distance_m"].asDouble() }
            assertEquals(distances.sorted(), distances)
            for (item in byDistance) {
                val truth = truths.first { it.id.toString() == item["id"].asString() }
                assertEquals(distanceM(home, expectedPoint(viewer, truth)), item["distance_m"].asDouble(), 0.01)
            }
            assertIds(visible, paged(viewer, "/shows?", truths), "$seed ${viewer.name} paged")
        }
        return withheld
    }

    private fun visible(
        viewer: Actor,
        show: Truth,
    ): Boolean {
        val host = show.hostId ?: return true
        if (viewer.id == host) return true
        if (viewer.id != null && setOf(viewer.id, host) in blocks) return false
        return show.visibility == "public" || isFriend(viewer, host)
    }

    private fun isFriend(
        viewer: Actor,
        host: UUID,
    ) = viewer.id != null && setOf(viewer.id, host) in friends

    private fun exactAllowed(
        viewer: Actor,
        show: Truth,
    ) = show.exact == null ||
        viewer.id == show.hostId ||
        show.reveal == "everyone" ||
        (show.reveal == "friends" && isFriend(viewer, show.hostId!!))

    private fun expectedPoint(
        viewer: Actor,
        show: Truth,
    ): LatLng =
        when {
            show.exact == null -> show.venuePoint!!
            exactAllowed(viewer, show) -> show.exact
            else -> show.public!!
        }

    private fun assertLocation(
        viewer: Actor,
        truth: Truth,
        item: JsonNode,
    ) {
        val expected = expectedPoint(viewer, truth)
        assertEquals(expected.lat, item["location"]["lat"].asDouble(), 1e-9, "${viewer.name} ${truth.id}")
        assertEquals(expected.lng, item["location"]["lng"].asDouble(), 1e-9)
        assertEquals(if (exactAllowed(viewer, truth)) "exact" else "approximate", item["location_precision"].asString())
        assertFalse(item.has("location_exact"))
    }

    private fun assertIds(
        expected: List<Truth>,
        page: JsonNode,
        what: String,
    ) = assertIds(expected, page["items"].toList(), what)

    private fun assertIds(
        expected: List<Truth>,
        items: List<JsonNode>,
        what: String,
    ) {
        assertEquals(expected.map { it.id }.toSet(), items.map { UUID.fromString(it["id"].asString()) }.toSet(), what)
        assertEquals(items.size, items.map { it["id"] }.toSet().size, "$what: duplicates")
    }

    private fun paged(
        viewer: Actor,
        path: String,
        truths: List<Truth>,
    ): List<JsonNode> {
        val items = mutableListOf<JsonNode>()
        var cursor: String? = null
        do {
            val page = get(viewer, "$path&limit=4" + (cursor?.let { "&cursor=$it" } ?: ""), truths)
            items += page["items"].toList()
            cursor = page["next_cursor"]?.takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        return items
    }

    private fun get(
        viewer: Actor,
        path: String,
        truths: List<Truth>,
    ): JsonNode {
        val (status, body) = getRaw(viewer, path, truths)
        assertEquals(200, status, path)
        body["items"].forEach { item ->
            assertLocation(viewer, truths.first { it.id.toString() == item["id"].asString() }, item)
        }
        return body
    }

    /** GETs [path] as [viewer] and fails if the body holds an exact point the viewer may not see. */
    private fun getRaw(
        viewer: Actor,
        path: String,
        truths: List<Truth>,
    ): Pair<Int, JsonNode> {
        val response =
            mockMvc
                .get(path) {
                    viewer.cookie?.let { cookie(it) }
                }.andReturn()
                .response
        val body = response.contentAsString
        for (truth in truths) {
            if (!exactAllowed(viewer, truth)) {
                assertFalse(truth.exact!!.lat.toString() in body, "${viewer.name} got the exact point of ${truth.id} from $path")
                assertFalse(truth.exact.lng.toString() in body, "${viewer.name} got the exact point of ${truth.id} from $path")
            }
        }
        return response.status to objectMapper.readTree(body)
    }

    private fun login(handle: String): Actor {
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
        val id = UUID.fromString(objectMapper.readTree(response.contentAsString)["id"].asString())
        return Actor(handle, id, Cookie("AUDIONEKT_SESSION", value.substringAfter("=").substringBefore(";")))
    }

    private fun post(
        actor: Actor,
        path: String,
        body: String,
    ): JsonNode {
        val response =
            mockMvc
                .post(path) {
                    cookie(actor.cookie!!)
                    header(BffClientHeaderFilter.HEADER_NAME, BffClientHeaderFilter.EXPECTED_VALUE)
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }.andReturn()
                .response
        assertTrue(response.status in 200..299, "$path $body: ${response.status} ${response.contentAsString}")
        return objectMapper.readTree(response.contentAsString.ifEmpty { "{}" })
    }

    private fun befriend(
        a: Actor,
        b: Actor,
    ) {
        post(a, "/friends/requests", """{"user_id":"${b.id}"}""")
        post(b, "/friends/requests", """{"user_id":"${a.id}"}""")
        friends += setOf(a.id!!, b.id!!)
    }

    private fun block(
        blocker: Actor,
        blocked: Actor,
    ) {
        post(blocker, "/blocks", """{"user_id":"${blocked.id}"}""")
        blocks += setOf(blocker.id!!, blocked.id!!)
    }

    private fun venue(
        n: Int,
        point: LatLng,
    ): Pair<UUID, LatLng> =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'Venue', ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, id, 'ticketmaster', :sid
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("lat", point.lat)
            .param("lng", point.lng)
            .param("sid", "venue-$n")
            .query(UUID::class.java)
            .single() to point

    private fun listedShow(venueId: UUID) {
        jdbc
            .sql(
                """
                INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, source, source_id)
                VALUES (:venue, 'Listed', :start, :date, 'America/Chicago', 'ticketmaster', :sid)
                """,
            ).param("venue", venueId)
            .param("start", start)
            .param("date", start.toLocalDate())
            .param("sid", "listed-$venueId")
            .update()
    }

    private fun neighborhood(
        slug: String,
        p: LatLng,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
                SELECT id, :slug, :slug, 'privacy-test', ST_Multi(ST_MakeEnvelope(:minLng, :minLat, :maxLng, :maxLat, 4326))
                FROM metros WHERE slug = 'chicago'
                """,
            ).param("slug", slug)
            .param("minLng", p.lng - BOX)
            .param("minLat", p.lat - BOX)
            .param("maxLng", p.lng + BOX)
            .param("maxLat", p.lat + BOX)
            .update()
    }

    private fun truths(): List<Truth> =
        jdbc
            .sql(
                """
                SELECT s.id, s.host_user_id, s.venue_id, s.visibility, s.reveal_exact_to,
                       ST_Y(v.location::geometry) AS v_lat, ST_X(v.location::geometry) AS v_lng,
                       ST_Y(s.location_exact::geometry) AS e_lat, ST_X(s.location_exact::geometry) AS e_lng,
                       ST_Y(s.location_public::geometry) AS p_lat, ST_X(s.location_public::geometry) AS p_lng
                FROM shows s LEFT JOIN venues v ON v.id = s.venue_id ORDER BY s.id
                """,
            ).query { rs, _ ->
                fun point(prefix: String): LatLng? {
                    val lat = rs.getDouble("${prefix}_lat")
                    return if (rs.wasNull()) null else LatLng(lat, rs.getDouble("${prefix}_lng"))
                }
                Truth(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("host_user_id", UUID::class.java),
                    rs.getObject("venue_id", UUID::class.java),
                    point("v"),
                    point("e"),
                    point("p"),
                    rs.getString("visibility"),
                    rs.getString("reveal_exact_to"),
                )
            }.list()

    private fun inBox(
        center: LatLng,
        point: LatLng,
    ) = point.lat in center.lat - BOX..center.lat + BOX && point.lng in center.lng - BOX..center.lng + BOX

    private fun distanceM(
        a: LatLng,
        b: LatLng,
    ): Double =
        jdbc
            .sql(
                "SELECT ST_Distance(ST_SetSRID(ST_MakePoint(:alng, :alat), 4326)::geography, " +
                    "ST_SetSRID(ST_MakePoint(:blng, :blat), 4326)::geography)",
            ).param("alat", a.lat)
            .param("alng", a.lng)
            .param("blat", b.lat)
            .param("blng", b.lng)
            .query(Double::class.java)
            .single()

    private companion object {
        /** Half-width in degrees of the box and neighborhood probes: about 90 m by 65 m, inside the 200 m jitter. */
        const val BOX = 0.0008
    }
}
