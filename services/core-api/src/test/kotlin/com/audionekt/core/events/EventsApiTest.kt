package com.audionekt.core.events

import com.audionekt.core.IntegrationTest
import com.audionekt.core.events.internal.EventsRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EventsApiTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var json: ObjectMapper

    @Autowired
    lateinit var repository: EventsRepository

    private val chicago = ZoneId.of("America/Chicago")

    // The Loop.
    private val lat = 41.8781
    private val lng = -87.6298

    @AfterEach
    fun cleanUp() {
        jdbc.sql("TRUNCATE shows, venue_sources, venues, neighborhoods CASCADE").update()
    }

    private fun JsonNode.list(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun getJson(url: String): JsonNode {
        val response = mockMvc.get(url).andReturn().response
        assertEquals(200, response.status, "$url: ${response.contentAsString}")
        assertEquals(MediaType.APPLICATION_JSON_VALUE, response.contentType)
        return json.readTree(response.contentAsString)
    }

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

    /** A venue [metres] east of the Loop. */
    private fun venue(
        name: String,
        metres: Double = 0.0,
        azimuth: Double = 90.0,
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id, city)
                SELECT :name, ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :m, radians(:az)), id,
                       'ticketmaster', gen_random_uuid()::text, 'Chicago'
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("lng", lng)
            .param("lat", lat)
            .param("m", metres)
            .param("az", azimuth)
            .query(UUID::class.java)
            .single()

    private fun show(
        venue: UUID,
        name: String,
        startsAt: OffsetDateTime,
        status: String = "scheduled",
        genre: String? = "Rock",
        tba: Boolean = false,
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, time_tba, status, genre, performers, source, source_id)
                VALUES (:venue, :name, :startsAt, :localDate, 'America/Chicago', :tba, :status, :genre, ARRAY['Band A', 'Band B'],
                        'ticketmaster', gen_random_uuid()::text)
                RETURNING id
                """,
            ).param("venue", venue)
            .param("name", name)
            .param("startsAt", startsAt)
            .param("localDate", startsAt.atZoneSameInstant(chicago).toLocalDate())
            .param("status", status)
            .param("genre", genre)
            .param("tba", tba)
            .query(UUID::class.java)
            .single()

    private fun at(value: String) = OffsetDateTime.parse(value)

    @Test
    fun `window includes shows at exactly from and to and nothing outside`() {
        val v = venue("Metro")
        show(v, "Before", at("2030-03-01T00:59:59Z"))
        show(v, "At from", at("2030-03-01T01:00:00Z"))
        show(v, "Middle", at("2030-03-05T01:00:00Z"))
        show(v, "At to", at("2030-03-10T01:00:00Z"))
        show(v, "After", at("2030-03-10T01:00:01Z"))
        assertEquals(
            listOf("At from", "Middle", "At to"),
            names("/shows?from=2030-03-01T01:00:00Z&to=2030-03-10T01:00:00Z"),
        )
        assertEquals(listOf("At from", "Middle", "At to"), names("/venues/$v/shows?from=2030-03-01T01:00:00Z&to=2030-03-10T01:00:00Z"))
    }

    @Test
    fun `dates are Chicago-local around midnight`() {
        val v = venue("Empty Bottle")
        // 23:30 CST on 14 Jan is 05:30 UTC on 15 Jan; 00:30 CST on 15 Jan is 06:30 UTC.
        show(v, "Late on the 14th", at("2030-01-15T05:30:00Z"))
        show(v, "Early on the 15th", at("2030-01-15T06:30:00Z"))
        assertEquals(listOf("Late on the 14th"), names("/shows?from=2030-01-14&to=2030-01-14"))
        assertEquals(listOf("Early on the 15th"), names("/shows?from=2030-01-15&to=2030-01-15"))
        assertEquals(listOf("Early on the 15th"), names("/shows?from=2030-01-15T00:00:00-06:00&to=2030-01-16"))
        val late = getJson("/shows?from=2030-01-14&to=2030-01-14")["items"][0]
        assertEquals("2030-01-15T05:30:00Z", late["starts_at"].asString())
        assertEquals("2030-01-14", late["local_date"].asString())
        assertEquals("America/Chicago", late["timezone"].asString())
    }

    @Test
    fun `default window is now through 90 days and excludes cancelled shows`() {
        val v = venue("Thalia Hall")
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        show(v, "Yesterday", now.minusDays(1))
        show(v, "Next week", now.plusDays(7))
        show(v, "Cancelled next week", now.plusDays(7).plusHours(1), status = "cancelled")
        show(v, "Postponed", now.plusDays(8), status = "postponed")
        show(v, "In 100 days", now.plusDays(100))
        assertEquals(listOf("Next week", "Postponed"), names("/shows"))
        assertEquals(listOf("Cancelled next week"), names("/shows?status=cancelled"))
        assertEquals(listOf("Next week", "Cancelled next week"), names("/shows?status=scheduled&status=cancelled"))
        assertEquals(listOf("Next week", "Postponed"), names("/venues/$v/shows"))
    }

    @Test
    fun `genre filter is case-insensitive and repeatable`() {
        val v = venue("Hideout")
        show(v, "Rock show", at("2030-05-01T17:00:00Z"), genre = "Rock")
        show(v, "Jazz show", at("2030-05-02T17:00:00Z"), genre = "Jazz")
        show(v, "Unknown", at("2030-05-03T17:00:00Z"), genre = null)
        val window = "from=2030-05-01&to=2030-05-31"
        assertEquals(listOf("Rock show"), names("/shows?$window&genre=rock"))
        assertEquals(listOf("Rock show", "Jazz show"), names("/shows?$window&genre=ROCK&genre=jazz"))
    }

    @Test
    fun `radius filters shows and venues by venue location, nearest first`() {
        val near = venue("Near", 400.0)
        val edge = venue("Edge", 999.0, 0.0)
        val far = venue("Far", 1001.0, 180.0)
        for (v in listOf(near, edge, far)) show(v, "Show", at("2030-06-01T17:00:00Z"))
        val shows = getJson("/shows?near=$lat,$lng&radius_m=1000&from=2030-06-01&to=2030-06-01")["items"].list()
        assertEquals(listOf("Near", "Edge"), shows.map { it["venue"]["name"].asString() })
        assertEquals(400.0, shows[0]["distance_m"].asDouble(), 0.5)
        assertEquals(near.toString(), shows[0]["venue"]["id"].asString())
        assertEquals(lat, shows[0]["venue"]["location"]["lat"].asDouble(), 0.01)
        assertEquals(listOf("Band A", "Band B"), shows[0]["performers"].list().map { it.asString() })
        assertEquals(listOf("Near", "Edge"), names("/venues?near=$lat,$lng&radius_m=1000"))
        assertTrue(getJson("/venues")["items"].list().none { it.has("distance_m") })
    }

    @Test
    fun `neighborhood filter goes through places and matches venue location`() {
        jdbc
            .sql(
                """
                INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
                SELECT id, 'the-loop', 'The Loop', 'test', ST_Multi(ST_MakeEnvelope(-87.64, 41.87, -87.62, 41.89, 4326))
                FROM metros WHERE slug = 'chicago'
                """,
            ).update()
        val inside = venue("Inside", 500.0)
        val outside = venue("Outside", 5000.0)
        show(inside, "In the Loop", at("2030-07-01T17:00:00Z"))
        show(outside, "Out of the Loop", at("2030-07-01T17:00:00Z"))
        assertEquals(listOf("In the Loop"), names("/shows?neighborhood=the-loop&from=2030-07-01&to=2030-07-01"))
        assertEquals(listOf("Inside"), names("/venues?neighborhood=the-loop"))
        problem("/shows?neighborhood=atlantis", 400)
    }

    @Test
    fun `has_upcoming_shows splits venues`() {
        val busy = venue("Busy")
        val quiet = venue("Quiet")
        val cancelled = venue("Only cancelled")
        show(busy, "Soon", OffsetDateTime.now(ZoneOffset.UTC).plusDays(3))
        show(quiet, "Past", OffsetDateTime.now(ZoneOffset.UTC).minusDays(3))
        show(cancelled, "Off", OffsetDateTime.now(ZoneOffset.UTC).plusDays(3), status = "cancelled")
        assertEquals(listOf("Busy"), names("/venues?has_upcoming_shows=true"))
        assertEquals(listOf("Only cancelled", "Quiet"), names("/venues?has_upcoming_shows=false"))
        assertEquals(3, getJson("/venues")["items"].size())
    }

    @Test
    fun `cursor paging walks shows once in order, by time and by distance`() {
        val venues = (1..4).map { venue("Venue $it", it * 200.0) }
        // Ten shows with ties on starts_at, spread over the four venues.
        val ids = (0 until 10).map { show(venues[it % 4], "Show $it", at("2030-08-01T17:00:00Z").plusHours((it / 3).toLong())) }
        for (base in listOf(
            "/shows?from=2030-08-01&to=2030-08-31&limit=3",
            "/shows?from=2030-08-01&to=2030-08-31&near=$lat,$lng&radius_m=5000&limit=3",
        )) {
            val seen = mutableListOf<JsonNode>()
            var cursor: String? = null
            do {
                val page = getJson(base + (cursor?.let { "&cursor=$it" } ?: ""))
                seen.addAll(page["items"].list())
                cursor = page["next_cursor"].takeUnless { it.isNull }?.asString()
            } while (cursor != null)
            assertEquals(ids.size, seen.size, "$base returned duplicates")
            assertEquals(ids.toSet(), seen.map { UUID.fromString(it["id"].asString()) }.toSet(), base)
            val keys =
                if ("near" in
                    base
                ) {
                    seen.map { it["distance_m"].asDouble() }
                } else {
                    seen.map { OffsetDateTime.parse(it["starts_at"].asString()).toEpochSecond().toDouble() }
                }
            assertEquals(keys.sorted(), keys, base)
        }
        val venuesSeen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = getJson("/venues?limit=3" + (cursor?.let { "&cursor=$it" } ?: ""))
            venuesSeen += page["items"].list().map { it["name"].asString() }
            cursor = page["next_cursor"].takeUnless { it.isNull }?.asString()
        } while (cursor != null)
        assertEquals(listOf("Venue 1", "Venue 2", "Venue 3", "Venue 4"), venuesSeen)
        problem("/shows?cursor=${getJson("/venues?limit=1")["next_cursor"].asString()}", 400)
    }

    @Test
    fun `details and 404s`() {
        val v = venue("Lincoln Hall")
        val cancelled = show(v, "Called off", at("2030-09-01T01:00:00Z"), status = "cancelled")
        val venue = getJson("/venues/$v")
        assertEquals("Lincoln Hall", venue["name"].asString())
        assertEquals("Chicago", venue["address"]["city"].asString())
        assertTrue(venue["url"].isNull)
        val show = getJson("/shows/$cancelled")
        assertEquals("cancelled", show["status"].asString())
        assertEquals(false, show["time_tba"].asBoolean())
        assertEquals(LocalDate.parse("2030-08-31").toString(), show["local_date"].asString())
        problem("/venues/${UUID.randomUUID()}", 404)
        problem("/venues/${UUID.randomUUID()}/shows", 404)
        problem("/shows/${UUID.randomUUID()}", 404)
        problem("/shows/nope", 400)
    }

    @Test
    fun `bad parameters are problem+json 400s naming the parameter`() {
        for ((url, parameter) in listOf(
            "/shows?from=next-week" to "from",
            "/shows?from=2030-02-01&to=2030-01-01" to "from",
            "/shows?status=sold_out" to "status",
            "/shows?near=41.9,-87.7&radius_m=60000" to "radius_m",
            "/shows?near=41.9,-87.7&radius_m=10&bbox=-88,41,-87,42" to "bbox",
            "/venues?bbox=1,2,3" to "bbox",
            "/venues?limit=0" to "limit",
        )) {
            assertEquals(parameter, problem(url, 400)["parameter"].asString(), url)
        }
    }

    @Test
    fun `OpenAPI spec documents the endpoints`() {
        val paths = getJson("/v3/api-docs")["paths"]
        for (path in listOf("/venues", "/venues/{id}", "/venues/{id}/shows", "/shows", "/shows/{id}")) {
            assertTrue(paths.has(path), "missing $path")
        }
        val params = paths["/shows"]["get"]["parameters"].list().map { it["name"].asString() }.toSet()
        assertTrue(
            params.containsAll(
                setOf("near", "radius_m", "bbox", "neighborhood", "from", "to", "genre", "status", "cursor", "ids", "venue_ids"),
            ),
            "$params",
        )
    }

    @Test
    fun `a TBA show stays upcoming for all of its local day`() {
        val tbaVenue = venue("TBA venue")
        val timedVenue = venue("Timed venue")
        // 15 Jan 2030 in Chicago (CST, UTC-6): a TBA show is stored at local midnight.
        show(tbaVenue, "TBA today", at("2030-01-15T06:00:00Z"), tba = true)
        show(timedVenue, "Timed just after midnight", at("2030-01-15T06:00:30Z"))
        val window = "&to=2030-01-31"
        for (now in listOf("2030-01-15T06:01:00Z", "2030-01-15T18:00:00Z", "2030-01-16T05:59:00Z")) {
            assertEquals(listOf("TBA today"), names("/shows?from=$now$window"), "at $now")
            assertEquals(listOf("TBA today"), names("/venues/$tbaVenue/shows?from=$now$window"), "at $now")
            assertEquals(
                listOf("TBA venue"),
                repository.venues(null, true, null, 50, at(now)).items.map { it.name },
                "at $now",
            )
        }
        // 00:01 the next day.
        assertEquals(emptyList(), names("/shows?from=2030-01-16T06:01:00Z$window"))
        assertEquals(emptyList(), repository.venues(null, true, null, 50, at("2030-01-16T06:01:00Z")).items)
        // Before the timed show both count, and the timed one is still excluded once it has started.
        assertEquals(listOf("TBA today", "Timed just after midnight"), names("/shows?from=2030-01-15T06:00:00Z$window"))
        assertEquals(
            listOf("Timed venue"),
            repository.venues(null, false, null, 50, at("2030-01-15T18:00:00Z")).items.map { it.name },
        )
    }

    @Test
    fun `the default window keeps today's TBA shows`() {
        val v = venue("Schubas")
        val today = OffsetDateTime.now(ZoneOffset.UTC).atZoneSameInstant(chicago).toLocalDate()
        val midnight = today.atStartOfDay(chicago).toOffsetDateTime()
        show(v, "TBA today", midnight, tba = true)
        show(v, "TBA yesterday", midnight.minusDays(1), tba = true)
        assertEquals(listOf("TBA today"), names("/shows"))
        assertEquals(listOf("Schubas"), names("/venues?has_upcoming_shows=true"))
    }

    @Test
    fun `paging is stable when TBA and timed shows share a day`() {
        val venues = (1..3).map { venue("Venue $it", it * 300.0) }
        val ids =
            (0 until 9).map {
                if (it % 2 == 0) {
                    show(venues[it % 3], "TBA $it", at("2030-02-10T06:00:00Z"), tba = true)
                } else {
                    show(venues[it % 3], "Timed $it", at("2030-02-10T18:00:00Z").plusHours(it.toLong()))
                }
            }
        for (base in listOf(
            "/shows?from=2030-02-10T17:00:00Z&to=2030-02-28&limit=2",
            "/shows?from=2030-02-10T17:00:00Z&to=2030-02-28&near=$lat,$lng&radius_m=5000&limit=2",
        )) {
            val seen = mutableListOf<UUID>()
            var cursor: String? = null
            do {
                val page = getJson(base + (cursor?.let { "&cursor=$it" } ?: ""))
                seen += page["items"].list().map { UUID.fromString(it["id"].asString()) }
                cursor = page["next_cursor"].takeUnless { it.isNull }?.asString()
            } while (cursor != null)
            assertEquals(ids.size, seen.size, base)
            assertEquals(ids.toSet(), seen.toSet(), base)
        }
    }

    @Test
    fun `ids returns those venues and shows in order, whatever their date or status`() {
        val a = venue("A")
        val b = venue("B")
        venue("C")
        val past = show(a, "Past", at("2020-01-01T02:00:00Z"))
        val cancelled = show(b, "Cancelled", at("2030-01-01T02:00:00Z"), status = "cancelled")
        show(b, "Other", at("2030-01-02T02:00:00Z"))
        val unknown = UUID.randomUUID()

        val venues = getJson("/venues?ids=$b,$unknown,$a")
        assertEquals(listOf("B", "A"), venues["items"].list().map { it["name"].asString() })
        assertTrue(venues["next_cursor"].isNull)
        val shows = getJson("/shows?ids=$cancelled,$unknown,$past")
        assertEquals(listOf("Cancelled", "Past"), shows["items"].list().map { it["name"].asString() })
        assertEquals(b.toString(), shows["items"][0]["venue"]["id"].asString())
        assertTrue(shows["next_cursor"].isNull)

        val ids = List(200) { UUID.randomUUID() }
        assertEquals(listOf("A"), names("/venues?ids=${(ids.drop(1) + a).joinToString(",")}"))
        for ((url, parameter) in listOf(
            "/venues?ids=${(ids + a).joinToString(",")}" to "ids",
            "/shows?ids=${(ids + past).joinToString(",")}" to "ids",
            "/venues?ids=$a&near=$lat,$lng&radius_m=10" to "ids",
            "/venues?ids=$a&neighborhood=pilsen" to "ids",
            "/venues?ids=$a&has_upcoming_shows=true" to "ids",
            "/shows?ids=$past&bbox=-88,41,-87,42" to "ids",
            "/shows?ids=$past&from=2030-01-01" to "ids",
            "/shows?ids=$past&venue_ids=$a" to "ids",
            "/shows?ids=$past&limit=10" to "ids",
            "/shows?ids=not-a-uuid" to "ids",
        )) {
            assertEquals(parameter, problem(url, 400)["parameter"].asString(), url)
        }
    }

    @Test
    fun `venue_ids lists shows of several venues with the usual window and status filters`() {
        val a = venue("A", 100.0)
        val b = venue("B", 200.0)
        val c = venue("C", 300.0)
        show(a, "A in", at("2030-03-01T02:00:00Z"))
        show(a, "A after", at("2030-04-02T02:00:00Z"))
        show(b, "B in", at("2030-03-02T02:00:00Z"))
        show(b, "B cancelled", at("2030-03-03T02:00:00Z"), status = "cancelled")
        show(c, "C in", at("2030-03-04T02:00:00Z"))
        val window = "from=2030-02-28&to=2030-03-31"

        val page = getJson("/shows?venue_ids=$a,$b&$window")
        assertEquals(listOf("A in", "B in"), page["items"].list().map { it["name"].asString() })
        assertEquals(listOf(a, b).map { it.toString() }, page["items"].list().map { it["venue"]["id"].asString() })
        assertEquals(listOf("A in", "B in", "B cancelled"), names("/shows?venue_ids=$a&venue_ids=$b&$window&status=scheduled,cancelled"))
        assertEquals(listOf("A in"), names("/shows?venue_ids=$a,$b&$window&near=$lat,$lng&radius_m=150"))
        assertEquals(listOf("A in"), names("/shows?venue_ids=$a,$b&$window&limit=1"))
        assertEquals(emptyList(), names("/shows?venue_ids=${UUID.randomUUID()}&$window"))
        val ids = List(201) { UUID.randomUUID() }.joinToString(",")
        assertEquals("venue_ids", problem("/shows?venue_ids=$ids", 400)["parameter"].asString())
        assertEquals("venue_ids", problem("/shows?venue_ids=x", 400)["parameter"].asString())
    }

    @Test
    fun `venue detail and list include sources with license and attribution`() {
        val multi = venue("Empty Bottle")
        val plain = venue("No Sources Yet", 100.0)
        val osmSynced = at("2026-12-10T10:00:00Z")
        val overtureSynced = at("2026-12-11T12:00:00Z")
        jdbc
            .sql(
                """
                INSERT INTO venue_sources (venue_id, source, source_id, license, attribution, raw, last_synced_at)
                VALUES (:v, 'overture', 'ov-1', 'CDLA-Permissive-2.0', '© Overture Maps Foundation (meta)', '{}'::jsonb, :ovSynced),
                       (:v, 'osm', 'node/123', 'ODbL-1.0', '© OpenStreetMap contributors', '{}'::jsonb, :osmSynced)
                """,
            ).param("v", multi)
            .param("ovSynced", overtureSynced)
            .param("osmSynced", osmSynced)
            .update()

        val detail = getJson("/venues/$multi")
        val sources = detail["sources"].list()
        assertEquals(2, sources.size)
        assertEquals("osm", sources[0]["source"].asString())
        assertEquals("node/123", sources[0]["source_id"].asString())
        assertEquals("ODbL-1.0", sources[0]["license"].asString())
        assertEquals("© OpenStreetMap contributors", sources[0]["attribution"].asString())
        assertEquals(osmSynced.toInstant(), OffsetDateTime.parse(sources[0]["last_synced_at"].asString()).toInstant())
        assertEquals("overture", sources[1]["source"].asString())
        assertEquals("ov-1", sources[1]["source_id"].asString())
        assertEquals("CDLA-Permissive-2.0", sources[1]["license"].asString())
        assertEquals("© Overture Maps Foundation (meta)", sources[1]["attribution"].asString())
        assertEquals(overtureSynced.toInstant(), OffsetDateTime.parse(sources[1]["last_synced_at"].asString()).toInstant())

        val batch = getJson("/venues?ids=$multi,$plain")["items"].list()
        assertEquals(listOf("osm", "overture"), batch[0]["sources"].list().map { it["source"].asString() })
        assertEquals(emptyList<JsonNode>(), batch[1]["sources"].list())

        val listed = getJson("/venues")["items"].list().associateBy { it["name"].asString() }
        assertEquals(2, listed.getValue("Empty Bottle")["sources"].size())
        assertEquals(0, listed.getValue("No Sources Yet")["sources"].size())
    }
}
