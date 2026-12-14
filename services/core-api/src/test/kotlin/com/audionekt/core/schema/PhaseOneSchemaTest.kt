package com.audionekt.core.schema

import com.audionekt.core.IntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Phase 1 tables (V2–V5). Each test removes the rows it added; the Chicago seed stays. */
class PhaseOneSchemaTest : IntegrationTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    @AfterEach
    fun cleanUp() {
        jdbc.sql("TRUNCATE shows, venues, place_sources, places, neighborhoods, ingestion_runs CASCADE").update()
    }

    private val chicagoId: UUID by lazy {
        jdbc.sql("SELECT id FROM metros WHERE slug = 'chicago'").query(UUID::class.java).single()
    }

    @Test
    fun `every Phase 1 table exists`() {
        val tables =
            jdbc
                .sql("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
                .query(String::class.java)
                .set()
        val expected = setOf("metros", "neighborhoods", "venues", "shows", "places", "place_sources", "ingestion_runs")
        assertTrue(tables.containsAll(expected), "missing: ${expected - tables}")
    }

    @Test
    fun `pg_trgm is enabled`() {
        val similarity = jdbc.sql("SELECT similarity('Reckless Records', 'Reckless Records Inc')").query(Double::class.java).single()
        assertTrue(similarity > 0.6, "similarity was $similarity")
    }

    @Test
    fun `Chicago is seeded with its center inside its bounds`() {
        val row =
            jdbc
                .sql(
                    """
                    SELECT name, timezone, ST_Y(center::geometry) AS lat, ST_X(center::geometry) AS lng,
                           ST_Contains(bounds, center::geometry) AS center_inside,
                           ST_Contains(bounds, ST_SetSRID(ST_MakePoint(-88.3, 41.76), 4326)) AS aurora_inside,
                           ST_Contains(bounds, ST_SetSRID(ST_MakePoint(-87.9, 43.04), 4326)) AS milwaukee_inside
                    FROM metros WHERE slug = 'chicago'
                    """,
                ).query()
                .singleRow()
        assertEquals("Chicago", row["name"])
        assertEquals("America/Chicago", row["timezone"])
        assertEquals(41.8781, row["lat"] as Double, 1e-6)
        assertEquals(-87.6298, row["lng"] as Double, 1e-6)
        assertEquals(true, row["center_inside"])
        assertEquals(true, row["aurora_inside"])
        assertEquals(false, row["milwaukee_inside"])
    }

    @Test
    fun `venues reject a duplicate source id`() {
        insertVenue("tm-1", -87.6298, 41.8781)
        assertThrows<DuplicateKeyException> { insertVenue("tm-1", -87.7, 41.9) }
    }

    @Test
    fun `shows reject a duplicate source id`() {
        val venue = insertVenue("tm-v", -87.6298, 41.8781)
        insertShow(venue, "tm-s")
        assertThrows<DuplicateKeyException> { insertShow(venue, "tm-s") }
    }

    @Test
    fun `place sources reject a duplicate source id`() {
        val place = insertPlace("Reckless Records", -87.6795, 41.9097)
        insertPlaceSource(place, "osm", "node/1")
        assertThrows<DuplicateKeyException> { insertPlaceSource(place, "osm", "node/1") }
        // The same id from another source is a different record.
        insertPlaceSource(place, "overture", "node/1")
    }

    @Test
    fun `venue sources reject a duplicate source id and unknown source`() {
        val venue = insertVenue("tm-v1", -87.6584, 41.9497, name = "Metro")
        insertVenueSource(venue, "osm", "node/1")
        assertThrows<DuplicateKeyException> { insertVenueSource(venue, "osm", "node/1") }
        insertVenueSource(venue, "overture", "node/1")
        assertThrows<DataIntegrityViolationException> { insertVenueSource(venue, "eventbrite", "e-1") }
    }

    @Test
    fun `enum-like columns reject unknown values`() {
        val venue = insertVenue("tm-v", -87.6298, 41.8781)
        assertThrows<DataIntegrityViolationException> { insertShow(venue, "tm-s", status = "onsale") }
        assertThrows<DataIntegrityViolationException> { insertPlace("Somewhere", -87.6, 41.9, category = "bar") }
        assertThrows<DataIntegrityViolationException> {
            jdbc
                .sql(
                    "INSERT INTO venues (name, location, metro_id, source, source_id) VALUES ('x', ST_GeogFromText('POINT(-87.6 41.9)'), :m, 'eventbrite', 'e-1')",
                ).param("m", chicagoId)
                .update()
        }
    }

    @Test
    fun `Ticketmaster rows need a source id but user rows do not`() {
        assertThrows<DataIntegrityViolationException> { insertVenue(null, -87.6, 41.9) }
        jdbc
            .sql(
                "INSERT INTO venues (name, location, metro_id, source) VALUES ('Basement', ST_GeogFromText('POINT(-87.6 41.9)'), :m, 'user')",
            ).param("m", chicagoId)
            .update()
    }

    @Test
    fun `radius query on venues location returns venues inside the radius`() {
        // Metro (Wrigleyville) at 3730 N Clark; Schubas about 400 m away; Empty Bottle about 6 km away.
        insertVenue("metro", -87.6584, 41.9497, name = "Metro")
        insertVenue("schubas", -87.6637, 41.9399, name = "Schubas")
        insertVenue("empty-bottle", -87.6866, 41.9001, name = "Empty Bottle")

        val within =
            jdbc
                .sql(
                    """
                    SELECT name FROM venues
                    WHERE ST_DWithin(location, ST_GeogFromText('SRID=4326;POINT(-87.6584 41.9497)'), 2000)
                    ORDER BY location <-> ST_GeogFromText('SRID=4326;POINT(-87.6584 41.9497)')
                    """,
                ).query(String::class.java)
                .list()
        assertEquals(listOf("Metro", "Schubas"), within)
    }

    @Test
    fun `containment query on neighborhoods boundary returns the containing neighborhood`() {
        insertNeighborhood("logan-square", "Logan Square", -87.73, 41.91, -87.68, 41.94)
        insertNeighborhood("pilsen", "Pilsen", -87.68, 41.84, -87.64, 41.86)

        val containing =
            jdbc
                .sql(
                    """
                    SELECT name FROM neighborhoods
                    WHERE ST_Contains(boundary, ST_SetSRID(ST_MakePoint(-87.7079, 41.9234), 4326))
                    """,
                ).query(String::class.java)
                .list()
        assertEquals(listOf("Logan Square"), containing)
    }

    @Test
    fun `neighborhood slugs are unique per metro`() {
        insertNeighborhood("pilsen", "Pilsen", -87.68, 41.84, -87.64, 41.86)
        assertThrows<DuplicateKeyException> { insertNeighborhood("pilsen", "Pilsen again", -87.68, 41.84, -87.64, 41.86) }
    }

    @Test
    fun `ingestion runs must be finished unless running`() {
        jdbc.sql("INSERT INTO ingestion_runs (source) VALUES ('noop')").update()
        jdbc.sql("INSERT INTO ingestion_runs (source, status, finished_at, inserted) VALUES ('noop', 'succeeded', now(), 3)").update()
        assertThrows<DataIntegrityViolationException> {
            jdbc.sql("INSERT INTO ingestion_runs (source, status) VALUES ('noop', 'succeeded')").update()
        }
    }

    private fun insertVenue(
        sourceId: String?,
        lng: Double,
        lat: Double,
        name: String = "Venue $sourceId",
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                VALUES (:name, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :metro, 'ticketmaster', :sourceId)
                RETURNING id
                """,
            ).param("name", name)
            .param("lng", lng)
            .param("lat", lat)
            .param("metro", chicagoId)
            .param("sourceId", sourceId)
            .query(UUID::class.java)
            .single()

    private fun insertShow(
        venue: UUID,
        sourceId: String,
        status: String = "scheduled",
    ) = jdbc
        .sql(
            """
            INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, status, performers, source, source_id)
            VALUES (:venue, 'Show', '2027-01-15T02:00:00Z', '2027-01-14', 'America/Chicago', :status,
                    ARRAY['Band A', 'Band B'], 'ticketmaster', :sourceId)
            """,
        ).param("venue", venue)
        .param("status", status)
        .param("sourceId", sourceId)
        .update()

    private fun insertPlace(
        name: String,
        lng: Double,
        lat: Double,
        category: String = "record_store",
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO places (name, category, location, metro_id)
                VALUES (:name, :category, ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :metro)
                RETURNING id
                """,
            ).param("name", name)
            .param("category", category)
            .param("lng", lng)
            .param("lat", lat)
            .param("metro", chicagoId)
            .query(UUID::class.java)
            .single()

    private fun insertPlaceSource(
        place: UUID,
        source: String,
        sourceId: String,
    ) = jdbc
        .sql(
            """
            INSERT INTO place_sources (place_id, source, source_id, license, attribution, raw, last_synced_at)
            VALUES (:place, :source, :sourceId, 'ODbL-1.0', '© OpenStreetMap contributors', '{}'::jsonb, now())
            """,
        ).param("place", place)
        .param("source", source)
        .param("sourceId", sourceId)
        .update()

    private fun insertVenueSource(
        venue: UUID,
        source: String,
        sourceId: String,
    ) = jdbc
        .sql(
            """
            INSERT INTO venue_sources (venue_id, source, source_id, license, attribution, raw, last_synced_at)
            VALUES (:venue, :source, :sourceId, 'ODbL-1.0', '© OpenStreetMap contributors', '{}'::jsonb, now())
            """,
        ).param("venue", venue)
        .param("source", source)
        .param("sourceId", sourceId)
        .update()

    private fun insertNeighborhood(
        slug: String,
        name: String,
        minLng: Double,
        minLat: Double,
        maxLng: Double,
        maxLat: Double,
    ) = jdbc
        .sql(
            """
            INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
            VALUES (:metro, :slug, :name, 'test', ST_Multi(ST_MakeEnvelope(:minLng, :minLat, :maxLng, :maxLat, 4326)))
            """,
        ).param("metro", chicagoId)
        .param("slug", slug)
        .param("name", name)
        .param("minLng", minLng)
        .param("minLat", minLat)
        .param("maxLng", maxLng)
        .param("maxLat", maxLat)
        .update()
}
