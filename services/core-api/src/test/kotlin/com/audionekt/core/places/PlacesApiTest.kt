package com.audionekt.core.places

import com.audionekt.core.IntegrationTest
import com.audionekt.core.places.api.AreaParams
import com.audionekt.core.places.api.PlacesApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlacesApiTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var json: ObjectMapper

    @Autowired
    lateinit var placesApi: PlacesApi

    // Wicker Park: Damen/North/Milwaukee.
    private val lat = 41.9104
    private val lng = -87.6776

    @AfterEach
    fun cleanUp() {
        jdbc.sql("TRUNCATE place_sources, places, neighborhoods CASCADE").update()
    }

    private fun getJson(url: String): JsonNode {
        val body =
            mockMvc
                .get(url)
                .andExpect {
                    status { isOk() }
                    content { contentType(MediaType.APPLICATION_JSON) }
                }.andReturn()
                .response.contentAsString
        return json.readTree(body)
    }

    private fun JsonNode.list(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun names(url: String): List<String> = getJson(url)["items"].list().map { it["name"].asString() }

    private fun problem(
        url: String,
        status: Int,
    ): JsonNode {
        val response = mockMvc.get(url).andReturn().response
        assertEquals(status, response.status, "$url: ${response.contentAsString}")
        assertEquals(MediaType.APPLICATION_PROBLEM_JSON_VALUE, response.contentType, url)
        return json.readTree(response.contentAsString)
    }

    /** A place [metres] from the test point at [azimuth] degrees. */
    private fun placeAt(
        name: String,
        metres: Double,
        azimuth: Double = 90.0,
        category: String = "record_store",
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO places (name, category, location, metro_id)
                SELECT :name, :category, ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :m, radians(:az)), id
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("category", category)
            .param("lng", lng)
            .param("lat", lat)
            .param("m", metres)
            .param("az", azimuth)
            .query(UUID::class.java)
            .single()

    private fun placeAtPoint(
        name: String,
        lng: Double,
        lat: Double,
        category: String = "record_store",
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO places (name, category, location, metro_id, address_line1, city)
                SELECT :name, :category, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, id, '1 Test St', 'Chicago'
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("category", category)
            .param("lng", lng)
            .param("lat", lat)
            .query(UUID::class.java)
            .single()

    private fun neighborhood(
        slug: String,
        minLng: Double,
        minLat: Double,
        maxLng: Double,
        maxLat: Double,
    ) = jdbc
        .sql(
            """
            INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
            SELECT id, :slug, initcap(replace(:slug, '-', ' ')), 'test',
                   ST_Multi(ST_MakeEnvelope(:minLng, :minLat, :maxLng, :maxLat, 4326))
            FROM metros WHERE slug = 'chicago'
            """,
        ).param("slug", slug)
        .param("minLng", minLng)
        .param("minLat", minLat)
        .param("maxLng", maxLng)
        .param("maxLat", maxLat)
        .update()

    @Test
    fun `near includes a place just inside the radius and excludes one just outside`() {
        placeAt("Inside", 999.0)
        placeAt("Edge", 1000.0 - 0.01)
        placeAt("Outside", 1001.0)
        assertEquals(listOf("Inside", "Edge"), names("/places?near=$lat,$lng&radius_m=1000"))
    }

    @Test
    fun `near sorts by distance and reports distance_m`() {
        placeAt("Far", 3000.0, 0.0)
        placeAt("Near", 100.0, 180.0)
        placeAt("Middle", 1500.0, 270.0)
        val items = getJson("/places?near=$lat,$lng&radius_m=5000")["items"]
        assertEquals(listOf("Near", "Middle", "Far"), items.list().map { it["name"].asString() })
        assertEquals(listOf(100.0, 1500.0, 3000.0), items.list().map { Math.round(it["distance_m"].asDouble()).toDouble() })
        assertEquals(lat + 0.0, items[0]["location"]["lat"].asDouble(), 0.01)
    }

    @Test
    fun `without near, places sort by name and carry no distance`() {
        placeAt("b", 10.0)
        placeAt("A", 20.0)
        placeAt("C", 30.0)
        val items = getJson("/places")["items"]
        assertEquals(3, items.size())
        assertTrue(items.list().none { it.has("distance_m") })
        assertTrue(items[0]["website"].isNull, "null fields are present as null")
        assertTrue(getJson("/places")["next_cursor"].isNull)
    }

    @Test
    fun `bbox includes a point on its edge and excludes one just past it`() {
        placeAtPoint("On west edge", -87.70, 41.91)
        placeAtPoint("On north-east corner", -87.65, 41.93)
        placeAtPoint("Inside", -87.68, 41.92)
        placeAtPoint("Just west", -87.7001, 41.91)
        placeAtPoint("Just north", -87.66, 41.9301)
        assertEquals(
            setOf("On west edge", "On north-east corner", "Inside"),
            names("/places?bbox=-87.70,41.90,-87.65,41.93").toSet(),
        )
    }

    @Test
    fun `neighborhood filter returns only places inside its boundary`() {
        neighborhood("logan-square", -87.73, 41.91, -87.68, 41.94)
        neighborhood("pilsen", -87.68, 41.84, -87.64, 41.86)
        placeAtPoint("Logan record store", -87.7079, 41.9234)
        placeAtPoint("Logan studio", -87.70, 41.92, "recording_studio")
        placeAtPoint("Pilsen record store", -87.66, 41.85)
        assertEquals(
            listOf("Logan record store"),
            names("/places?category=record_store&neighborhood=logan-square"),
        )
        assertEquals(
            listOf("Logan record store", "Logan studio"),
            names("/places?category=record_store&category=recording_studio&neighborhood=logan-square&metro=chicago"),
        )
        assertNotNull(placesApi.findNeighborhood("pilsen"))
        assertNull(placesApi.findNeighborhood("pilsen", "nyc"))
        assertNotNull(placesApi.resolveArea(AreaParams(neighborhood = "pilsen")))
    }

    @Test
    fun `cursor paging walks every place once in order, by name and by distance`() {
        val expected = (1..11).map { placeAt(if (it % 3 == 0) "Same name" else "Place %02d".format(it), it * 100.0) }
        for (base in listOf("/places?limit=3", "/places?near=$lat,$lng&radius_m=5000&limit=3")) {
            val seen = mutableListOf<JsonNode>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = getJson(base + (cursor?.let { "&cursor=$it" } ?: ""))
                seen.addAll(page["items"].list())
                cursor = page["next_cursor"].takeUnless { it.isNull }?.asString()
                pages++
            } while (cursor != null)
            assertEquals(4, pages, base)
            assertEquals(expected.toSet(), seen.map { UUID.fromString(it["id"].asString()) }.toSet(), base)
            assertEquals(expected.size, seen.size, "$base returned duplicates")
            if ("near" in base) {
                assertEquals(expected, seen.map { UUID.fromString(it["id"].asString()) })
            } else {
                val keys = seen.map { it["name"].asString() to it["id"].asString() }
                assertEquals(keys.map { it.first }, keys.map { it.first }.sorted(), base)
            }
        }
    }

    @Test
    fun `place detail lists its sources with license and attribution`() {
        val id = placeAtPoint("Reckless Records", -87.6776, 41.9104)
        jdbc
            .sql(
                """
                INSERT INTO place_sources (place_id, source, source_id, license, attribution, raw, last_synced_at) VALUES
                    (:id, 'osm', 'node/1', 'ODbL-1.0', '© OpenStreetMap contributors', '{}', now()),
                    (:id, 'overture', 'abc', 'CDLA-Permissive-2.0', '© Overture Maps Foundation (meta)', '{}', now())
                """,
            ).param("id", id)
            .update()
        val place = getJson("/places/$id")
        assertEquals("Reckless Records", place["name"].asString())
        assertEquals("chicago", place["metro"].asString())
        assertEquals("1 Test St", place["address"]["line1"].asString())
        assertEquals(-87.6776, place["location"]["lng"].asDouble(), 1e-9)
        assertEquals(listOf("osm", "overture"), place["sources"].list().map { it["source"].asString() })
        assertEquals("ODbL-1.0", place["sources"][0]["license"].asString())
        assertEquals("© OpenStreetMap contributors", place["sources"][0]["attribution"].asString())
        assertTrue(!place["sources"][0].has("raw"))

        problem("/places/${UUID.randomUUID()}", 404)
        problem("/places/not-a-uuid", 400)

        val other = placeAt("Other", 50.0)
        for (url in listOf("/places", "/places?ids=$other,$id", "/places?near=$lat,$lng&radius_m=1000")) {
            val items = getJson(url)["items"].list().associateBy { it["name"].asString() }
            val sources = items.getValue("Reckless Records")["sources"].list()
            assertEquals(listOf("osm", "overture"), sources.map { it["source"].asString() }, url)
            assertEquals("CDLA-Permissive-2.0", sources[1]["license"].asString(), url)
            assertEquals(0, items.getValue("Other")["sources"].size(), url)
        }
    }

    @Test
    fun `metro by slug has its name, time zone and center, and 404s when unknown`() {
        val chicago = getJson("/metros/chicago")
        assertEquals("Chicago", chicago["name"].asString())
        assertEquals("America/Chicago", chicago["timezone"].asString())
        assertEquals(41.8781, chicago["center"]["lat"].asDouble(), 1e-6)
        assertEquals(-87.6298, chicago["center"]["lng"].asDouble(), 1e-6)
        assertTrue(!chicago.has("distance_m"))
        assertEquals(chicagoId(), UUID.fromString(chicago["id"].asString()))
        problem("/metros/atlantis", 404)
    }

    @Test
    fun `metros by id come back in order, skipping unknown ids`() {
        val chicago = chicagoId()
        val unknown = UUID.randomUUID()
        val page = getJson("/metros?ids=$unknown,$chicago,$chicago")
        assertEquals(listOf("chicago"), page["items"].list().map { it["slug"].asString() })
        assertEquals(chicago.toString(), page["items"][0]["id"].asString())
        assertEquals("America/Chicago", page["items"][0]["timezone"].asString())
        assertTrue(page["next_cursor"].isNull)
        assertEquals(0, getJson("/metros?ids=$unknown")["items"].size())
        val tooMany = List(201) { UUID.randomUUID() }.joinToString(",")
        for (url in listOf("/metros?ids=$tooMany", "/metros?ids=", "/metros?ids=nope")) {
            assertEquals("ids", problem(url, 400)["parameter"].asString(), url)
        }
        problem("/metros", 400)
    }

    private fun chicagoId(): UUID = jdbc.sql("SELECT id FROM metros WHERE slug = 'chicago'").query(UUID::class.java).single()

    @Test
    fun `nearest metro snaps within 150 km and 404s beyond`() {
        // Milwaukee is ~130 km from the Loop; Madison ~200 km.
        val chicago = getJson("/metros/nearest?lat=43.0389&lng=-87.9065")
        assertEquals("chicago", chicago["slug"].asString())
        assertEquals("America/Chicago", chicago["timezone"].asString())
        assertEquals(41.8781, chicago["center"]["lat"].asDouble(), 1e-6)
        assertTrue(chicago["distance_m"].asDouble() in 125_000.0..135_000.0)
        problem("/metros/nearest?lat=43.0731&lng=-89.4012", 404)
        problem("/metros/nearest?lat=95&lng=-87", 400)
        problem("/metros/nearest?lat=41", 400)
    }

    @Test
    fun `metro neighborhoods list names and slugs, with optional GeoJSON`() {
        neighborhood("pilsen", -87.68, 41.84, -87.64, 41.86)
        neighborhood("logan-square", -87.73, 41.91, -87.68, 41.94)
        val plain = getJson("/metros/chicago/neighborhoods")["items"]
        assertEquals(listOf("logan-square", "pilsen"), plain.list().map { it["slug"].asString() })
        assertEquals("Logan Square", plain[0]["name"].asString())
        assertTrue(!plain[0].has("geometry"))
        val geometry = getJson("/metros/chicago/neighborhoods?geometry=true")["items"][0]["geometry"]
        assertEquals("MultiPolygon", geometry["type"].asString())
        problem("/metros/atlantis/neighborhoods", 404)
    }

    @Test
    fun `bad parameters are problem+json 400s naming the parameter`() {
        for ((url, parameter) in listOf(
            "/places?category=bakery" to "category",
            "/places?near=91,0&radius_m=10" to "near",
            "/places?near=41.9,-87.7&radius_m=50001" to "radius_m",
            "/places?near=41.9,-87.7" to "radius_m",
            "/places?bbox=-87.6,41.9,-87.7,42" to "bbox",
            "/places?bbox=-87.7,41.9,-87.6,42&neighborhood=pilsen" to "neighborhood",
            "/places?neighborhood=atlantis" to "neighborhood",
            "/places?limit=500" to "limit",
            "/places?cursor=garbage" to "cursor",
        )) {
            val problem = problem(url, 400)
            assertEquals(parameter, problem["parameter"].asString(), url)
            assertEquals(400, problem["status"].asInt(), url)
        }
        problem("/places?radius_m=ten", 400)
    }

    @Test
    fun `OpenAPI spec documents the endpoints`() {
        val spec = getJson("/v3/api-docs")
        assertEquals("audionekt core API", spec["info"]["title"].asString())
        val paths = spec["paths"]
        for (path in listOf("/places", "/places/{id}", "/metros/nearest", "/metros/{slug}", "/metros/{slug}/neighborhoods")) {
            assertTrue(paths.has(path), "missing $path")
        }
        val params = paths["/places"]["get"]["parameters"].list().map { it["name"].asString() }.toSet()
        assertTrue(params.containsAll(setOf("category", "near", "radius_m", "bbox", "neighborhood", "limit", "cursor", "ids")), "$params")
    }

    @Test
    fun `summaries carry description and claimed_at, like the detail`() {
        val claimed = placeAt("Claimed", 100.0)
        val plain = placeAt("Plain", 200.0)
        val at = java.time.OffsetDateTime.parse("2026-11-01T12:00:00Z")
        jdbc
            .sql("UPDATE places SET description = 'Two live rooms', claimed_at = :at WHERE id = :id")
            .param("at", at)
            .param("id", claimed)
            .update()
        for (url in listOf("/places?ids=$claimed,$plain", "/places", "/places?near=$lat,$lng&radius_m=1000")) {
            val items = getJson(url)["items"].list().associateBy { it["name"].asString() }
            assertEquals("Two live rooms", items.getValue("Claimed")["description"].asString(), url)
            assertEquals(
                at.toInstant(),
                java.time.OffsetDateTime
                    .parse(items.getValue("Claimed")["claimed_at"].asString())
                    .toInstant(),
                url,
            )
            assertTrue(items.getValue("Plain")["description"].isNull, url)
            assertTrue(items.getValue("Plain")["claimed_at"].isNull, url)
        }
        val detail = getJson("/places/$claimed")
        assertEquals("Two live rooms", detail["description"].asString())
        assertEquals(
            at.toInstant(),
            java.time.OffsetDateTime
                .parse(detail["claimed_at"].asString())
                .toInstant(),
        )
    }

    @Test
    fun `ids returns those places in order, skipping unknown ids`() {
        val a = placeAt("A", 100.0)
        val b = placeAt("B", 200.0, category = "recording_studio")
        placeAt("C", 300.0)
        val unknown = UUID.randomUUID()
        val page = getJson("/places?ids=$b,$unknown,$a,$b")
        assertEquals(listOf("B", "A"), page["items"].list().map { it["name"].asString() })
        assertTrue(page["next_cursor"].isNull)
        assertEquals(listOf("A"), names("/places?ids=$unknown&ids=$a"))
        assertEquals(emptyList(), names("/places?ids=$unknown"))
        val ids = List(200) { UUID.randomUUID() }
        assertEquals(listOf("A"), names("/places?ids=${(ids.drop(1) + a).joinToString(",")}"))
        for ((url, parameter) in listOf(
            "/places?ids=${(ids + a).joinToString(",")}" to "ids",
            "/places?ids=" to "ids",
            "/places?ids=nope" to "ids",
            "/places?ids=$a&near=$lat,$lng&radius_m=10" to "ids",
            "/places?ids=$a&bbox=-88,41,-87,42" to "ids",
            "/places?ids=$a&neighborhood=pilsen" to "ids",
            "/places?ids=$a&category=record_store" to "ids",
            "/places?ids=$a&cursor=x" to "ids",
        )) {
            assertEquals(parameter, problem(url, 400)["parameter"].asString(), url)
        }
    }
}
