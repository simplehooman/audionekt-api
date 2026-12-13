package com.audionekt.core.tiles

import com.audionekt.core.IntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Types
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.tan
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Martin function sources in the tiles schema (V7) and the tiles_reader role. */
class TilesTest : IntegrationTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var postgres: PostgreSQLContainer

    @Autowired
    lateinit var dataSource: DataSource

    private val chicago = ZoneId.of("America/Chicago")

    // The Loop, and the z12 tile containing it.
    private val lat = 41.8781
    private val lng = -87.6298
    private val loop = tileAt(12, lat, lng)

    private val layers = listOf("venues", "places", "neighborhoods")
    private val properties =
        mapOf(
            "venues" to setOf("id", "name", "upcoming_show_count", "next_show_at"),
            "places" to setOf("id", "name", "category"),
            "neighborhoods" to setOf("id", "slug", "name"),
        )

    @AfterEach
    fun cleanUp() {
        jdbc.sql("TRUNCATE shows, venues, place_sources, places, neighborhoods CASCADE").update()
    }

    private fun tileAt(
        z: Int,
        lat: Double,
        lng: Double,
    ): Triple<Int, Int, Int> {
        val n = 1 shl z
        val x = floor((lng + 180) / 360 * n).toInt()
        val y = floor((1 - asinh(tan(Math.toRadians(lat))) / PI) / 2 * n).toInt()
        return Triple(z, x, y)
    }

    private fun tile(
        layer: String,
        params: String? = null,
        at: Triple<Int, Int, Int> = loop,
    ): ByteArray =
        jdbc
            .sql("SELECT tiles.$layer(:z, :x, :y, CAST(:params AS json))")
            .param("z", at.first)
            .param("x", at.second)
            .param("y", at.third)
            .param("params", params, Types.VARCHAR)
            .query(ByteArray::class.java)
            .single()

    private fun features(
        layer: String,
        params: String? = null,
    ): List<Mvt.Feature> {
        val decoded = Mvt.decode(tile(layer, params))
        if (decoded.isEmpty()) return emptyList()
        assertEquals(listOf(layer), decoded.map { it.name })
        return decoded.single().features
    }

    private fun venues(params: String? = null): Map<String, Map<String, Any?>> =
        features("venues", params).associate { it.properties["name"] as String to it.properties }

    private fun venue(
        name: String,
        metres: Double = 0.0,
    ): UUID =
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT :name, ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :m, radians(90)), id,
                       'ticketmaster', gen_random_uuid()::text
                FROM metros WHERE slug = 'chicago'
                RETURNING id
                """,
            ).param("name", name)
            .param("lng", lng)
            .param("lat", lat)
            .param("m", metres)
            .query(UUID::class.java)
            .single()

    private fun show(
        venue: UUID,
        startsAt: OffsetDateTime,
        status: String = "scheduled",
        genre: String = "Rock",
        tba: Boolean = false,
    ) = jdbc
        .sql(
            """
            INSERT INTO shows (venue_id, name, starts_at, local_date, timezone, time_tba, status, genre, source, source_id)
            VALUES (:venue, 'Show', :startsAt, :localDate, 'America/Chicago', :tba, :status, :genre, 'ticketmaster',
                    gen_random_uuid()::text)
            """,
        ).param("venue", venue)
        .param("startsAt", startsAt)
        .param("localDate", startsAt.atZoneSameInstant(chicago).toLocalDate())
        .param("tba", tba)
        .param("status", status)
        .param("genre", genre)
        .update()

    private fun place(
        name: String,
        category: String,
        metres: Double = 0.0,
    ) = jdbc
        .sql(
            """
            INSERT INTO places (name, category, location, metro_id)
            SELECT :name, :category, ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, :m, radians(0)), id
            FROM metros WHERE slug = 'chicago'
            """,
        ).param("name", name)
        .param("category", category)
        .param("lng", lng)
        .param("lat", lat)
        .param("m", metres)
        .update()

    private fun neighborhood(slug: String) =
        jdbc
            .sql(
                """
                INSERT INTO neighborhoods (metro_id, slug, name, source, boundary)
                SELECT id, :slug, 'The Loop', 'test', ST_Multi(ST_Buffer(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326), 0.01))
                FROM metros WHERE slug = 'chicago'
                """,
            ).param("slug", slug)
            .param("lng", lng)
            .param("lat", lat)
            .update()

    private fun seed() {
        show(venue("Metro"), OffsetDateTime.now(ZoneOffset.UTC).plusDays(1))
        place("Reckless Records", "record_store")
        neighborhood("loop")
    }

    @Test
    fun `every layer has features in a Chicago z12 tile and none far away or below its min zoom`() {
        seed()
        for (layer in layers) {
            assertTrue(features(layer).isNotEmpty(), layer)
            assertEquals(0, tile(layer, at = Triple(12, 0, 0)).size, layer)
            assertEquals(0, tile(layer, at = tileAt(7, lat, lng)).size, layer)
            assertEquals(0, tile(layer, at = Triple(12, 5000, 0)).size, layer)
        }
        assertEquals(
            3,
            Mvt
                .decode(tile("neighborhoods", at = tileAt(8, lat, lng)))
                .single()
                .features
                .single()
                .type,
        )
    }

    @Test
    fun `features carry only the listed properties`() {
        seed()
        for (layer in layers) {
            for (feature in features(layer)) assertEquals(properties[layer], feature.properties.keys, layer)
        }
        assertEquals(
            mapOf("slug" to "loop", "name" to "The Loop"),
            features("neighborhoods").single().properties.filterKeys { it != "id" },
        )
        assertEquals("record_store", features("places").single().properties["category"])
    }

    @Test
    fun `venues count non-cancelled shows in the window, keeping today's TBA shows`() {
        val today = LocalDate.now(chicago)
        val midnight = today.atStartOfDay(chicago).toOffsetDateTime()
        val busy = venue("Busy")
        show(busy, midnight, tba = true)
        show(busy, midnight.minusDays(1).plusHours(20))
        show(busy, midnight.plusDays(1).plusHours(20), status = "cancelled")
        show(busy, midnight.plusDays(20).plusHours(20), genre = "Jazz")
        show(busy, midnight.plusDays(40).plusHours(20))
        show(venue("Cancelled only", 100.0), midnight.plusDays(2).plusHours(20), status = "cancelled")
        venue("Empty", 200.0)

        val default = venues()
        assertEquals(setOf("Busy"), default.keys)
        assertEquals(2, (default.getValue("Busy")["upcoming_show_count"] as Number).toInt())
        assertEquals(midnight.toInstant(), OffsetDateTime.parse(default.getValue("Busy")["next_show_at"] as String).toInstant())

        val all = venues("""{"has_shows": "false"}""")
        assertEquals(setOf("Busy", "Cancelled only", "Empty"), all.keys)
        assertEquals(0, (all.getValue("Empty")["upcoming_show_count"] as Number).toInt())
        assertEquals(setOf("id", "name", "upcoming_show_count"), all.getValue("Empty").keys)

        val dates = """{"from": "${today.plusDays(1)}", "to": "${today.plusDays(45)}"}"""
        assertEquals(2, (venues(dates).getValue("Busy")["upcoming_show_count"] as Number).toInt())
        val instants = """{"from": "${midnight.plusDays(19)}", "to": "${midnight.plusDays(21)}"}"""
        assertEquals(1, (venues(instants).getValue("Busy")["upcoming_show_count"] as Number).toInt())
        assertEquals(1, (venues("""{"genre": "jazz, blues"}""").getValue("Busy")["upcoming_show_count"] as Number).toInt())
        assertEquals(emptySet(), venues("""{"genre": "polka"}""").keys)
    }

    @Test
    fun `OSM and Overture venues without shows appear only with has_shows=false`() {
        val tomorrow = OffsetDateTime.now(ZoneOffset.UTC).plusDays(1)
        show(venue("Ticketmaster With Show"), tomorrow)
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'OSM Quiet', ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, 100, radians(90)), id, 'osm', 'node/1'
                FROM metros WHERE slug = 'chicago'
                """,
            ).param("lng", lng)
            .param("lat", lat)
            .update()
        jdbc
            .sql(
                """
                INSERT INTO venues (name, location, metro_id, source, source_id)
                SELECT 'Overture Quiet', ST_Project(ST_SetSRID(ST_MakePoint(:lng, :lat), 4326)::geography, 200, radians(90)), id, 'overture', 'ov-1'
                FROM metros WHERE slug = 'chicago'
                """,
            ).param("lng", lng)
            .param("lat", lat)
            .update()

        assertEquals(setOf("Ticketmaster With Show"), venues().keys)
        val all = venues("""{"has_shows": "false"}""")
        assertEquals(setOf("Ticketmaster With Show", "OSM Quiet", "Overture Quiet"), all.keys)
        assertEquals(0, (all.getValue("OSM Quiet")["upcoming_show_count"] as Number).toInt())
        assertEquals(0, (all.getValue("Overture Quiet")["upcoming_show_count"] as Number).toInt())
    }

    @Test
    fun `venue counts ignore user-created shows`() {
        val tomorrow =
            LocalDate
                .now(chicago)
                .plusDays(1)
                .atStartOfDay(chicago)
                .toOffsetDateTime()
                .plusHours(20)
        val counted = venue("Counted")
        show(counted, tomorrow)
        val host =
            jdbc
                .sql("INSERT INTO users (handle, display_name) VALUES ('tiles_host', 'Host') RETURNING id")
                .query(UUID::class.java)
                .single()
        try {
            for (venue in listOf(counted, venue("User shows only", 100.0))) {
                jdbc
                    .sql(
                        """
                        INSERT INTO shows (source, host_user_id, venue_id, name, starts_at, local_date, timezone)
                        VALUES ('user', :host, :venue, 'House show', :startsAt, :localDate, 'America/Chicago')
                        """,
                    ).param("host", host)
                    .param("venue", venue)
                    .param("startsAt", tomorrow)
                    .param("localDate", tomorrow.atZoneSameInstant(chicago).toLocalDate())
                    .update()
            }
            val default = venues()
            assertEquals(setOf("Counted"), default.keys)
            assertEquals(1, (default.getValue("Counted")["upcoming_show_count"] as Number).toInt())
            assertEquals(0, (venues("""{"has_shows": "false"}""").getValue("User shows only")["upcoming_show_count"] as Number).toInt())
        } finally {
            jdbc.sql("DELETE FROM shows WHERE source = 'user'").update()
            jdbc.sql("DELETE FROM users WHERE id = :id").param("id", host).update()
        }
    }

    @Test
    fun `bad query_params are ignored`() {
        show(venue("Metro"), OffsetDateTime.now(ZoneOffset.UTC).plusDays(1))
        place("Studio", "recording_studio")
        place("Store", "record_store", 50.0)
        neighborhood("loop")
        val bad =
            listOf(
                null,
                "{}",
                "[1, 2]",
                "\"text\"",
                "42",
                "null",
                """{"from": "garbage", "to": 42, "genre": "", "has_shows": "maybe", "category": "bakery"}""",
                """{"from": "2030-02-31", "to": "2030-13-01T00:00:00Z", "genre": [1], "has_shows": {}, "category": ",,"}""",
                """{"from": 20300101, "to": true, "genre": {"a": 1}, "has_shows": 0, "category": ["record_store"]}""",
            )
        for (params in bad) {
            assertEquals(setOf("Metro"), venues(params).keys, params)
            assertEquals(2, features("places", params).size, params)
            assertEquals(1, features("neighborhoods", params).size, params)
        }
        val studios = features("places", """{"category": "Recording_Studio, bakery"}""")
        assertEquals(listOf("Studio"), studios.map { it.properties["name"] })
    }

    @Test
    fun `tiles_reader can execute the tile functions and read nothing else`() {
        seed()
        DriverManager.getConnection(postgres.jdbcUrl, "tiles_reader", TILES_DB_PASSWORD).use { conn ->
            for (layer in layers) {
                conn.prepareStatement("SELECT tiles.$layer(?, ?, ?, '{}'::json)").use { st ->
                    st.setInt(1, loop.first)
                    st.setInt(2, loop.second)
                    st.setInt(3, loop.third)
                    st.executeQuery().use { rs ->
                        rs.next()
                        assertTrue(rs.getBytes(1).isNotEmpty(), layer)
                    }
                }
            }
            val tables =
                listOf("venues", "venue_sources", "shows", "places", "place_sources", "neighborhoods", "metros", "ingestion_runs")
            for (table in tables) {
                val denied = assertThrows<SQLException> { conn.createStatement().use { it.executeQuery("SELECT * FROM public.$table") } }
                assertEquals("42501", denied.sqlState, table)
            }
        }
        val readable =
            jdbc
                .sql(
                    """
                    SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND c.relkind IN ('r', 'v', 'm', 'p')
                      AND has_table_privilege('tiles_reader', c.oid, 'SELECT')
                    """,
                ).query(String::class.java)
                .list()
        // PostGIS grants SELECT on its EPSG table and geometry catalog views to everyone.
        assertEquals(setOf("spatial_ref_sys", "geometry_columns", "geography_columns"), readable.toSet())
        val executable =
            jdbc
                .sql(
                    """
                    SELECT p.proname || ':' || p.prosecdef || ':' || array_to_string(p.proconfig, ';')
                    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = 'tiles' ORDER BY p.proname
                    """,
                ).query(String::class.java)
                .list()
        assertEquals(3, executable.size, "$executable")
        for (row in executable) assertTrue(row.orEmpty().contains(":true:search_path=pg_catalog, public"), row)
        val granted =
            jdbc
                .sql(
                    """
                    SELECT p.proname FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = 'tiles' AND has_function_privilege('tiles_reader', p.oid, 'EXECUTE') ORDER BY 1
                    """,
                ).query(String::class.java)
                .list()
        assertEquals(listOf("neighborhoods", "places", "venues"), granted)
        val publicExecute =
            jdbc
                .sql(
                    """
                    SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = 'tiles' AND has_function_privilege('public', p.oid, 'EXECUTE')
                    """,
                ).query(Int::class.java)
                .single()
        assertEquals(0, publicExecute)
    }

    @Test
    fun `tile queries use the geometry indexes`() {
        seed()
        val plans =
            dataSource.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.execute("LOAD 'auto_explain'")
                    st.execute("SET auto_explain.log_min_duration = 0")
                    st.execute("SET auto_explain.log_nested_statements = on")
                    st.execute("SET auto_explain.log_level = notice")
                    st.execute("SET enable_seqscan = off")
                }
                try {
                    layers.associateWith { layer ->
                        conn.createStatement().use { st ->
                            st.execute("SELECT tiles.$layer(${loop.first}, ${loop.second}, ${loop.third}, '{}')")
                            generateSequence(st.warnings) { it.nextWarning }.joinToString("\n") { it.message ?: "" }
                        }
                    }
                } finally {
                    conn.createStatement().use { it.execute("RESET ALL") }
                }
            }
        assertTrue("venues_location_geometry_idx" in plans.getValue("venues"), plans.getValue("venues"))
        assertTrue("places_location_geometry_idx" in plans.getValue("places"), plans.getValue("places"))
        assertTrue("neighborhoods_boundary_idx" in plans.getValue("neighborhoods"), plans.getValue("neighborhoods"))
    }
}
