package com.audionekt.core.schema

import com.audionekt.core.IntegrationTest
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Migrations apply on top of the V1 baseline, not only on a fresh database (the app's own). */
class MigrationPathTest : IntegrationTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var postgres: PostgreSQLContainer

    @Test
    fun `migrations apply on top of V1`() {
        jdbc.sql("DROP DATABASE IF EXISTS migration_path").update()
        jdbc.sql("CREATE DATABASE migration_path").update()
        val url = postgres.jdbcUrl.replace("/${postgres.databaseName}", "/migration_path")

        fun flyway(target: String) =
            Flyway
                .configure()
                .dataSource(url, postgres.username, postgres.password)
                .placeholders(mapOf("tiles_db_password" to TILES_DB_PASSWORD))
                .target(target)
                .load()

        assertEquals("1", flyway("1").migrate().targetSchemaVersion)
        flyway("latest").migrate()

        val applied =
            flyway("latest")
                .info()
                .applied()
                .filter { it.state.isApplied && !it.state.isFailed }
                .map { it.version.version }
        val available =
            flyway("latest")
                .info()
                .all()
                .map { it.version.version }
        assertEquals(available, applied)
        assertEquals("1", applied.first())
        jdbc.sql("DROP DATABASE migration_path").update()
    }

    @Test
    fun `V16 backfills venue_sources for Ticketmaster venues and allows osm and overture`() {
        jdbc.sql("DROP DATABASE IF EXISTS venue_sources_backfill").update()
        jdbc.sql("CREATE DATABASE venue_sources_backfill").update()
        val url = postgres.jdbcUrl.replace("/${postgres.databaseName}", "/venue_sources_backfill")

        fun flyway(target: String) =
            Flyway
                .configure()
                .dataSource(url, postgres.username, postgres.password)
                .placeholders(mapOf("tiles_db_password" to TILES_DB_PASSWORD))
                .target(target)
                .load()

        try {
            flyway("15").migrate()
            val syncedAt = OffsetDateTime.parse("2026-12-01T12:00:00Z")
            lateinit var tmSynced: UUID
            lateinit var tmUnsynced: UUID
            DriverManager.getConnection(url, postgres.username, postgres.password).use { conn ->
                val chicagoId =
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT id FROM metros WHERE slug = 'chicago'").use { rs ->
                            rs.next()
                            rs.getObject(1, UUID::class.java)
                        }
                    }
                conn
                    .prepareStatement(
                        """
                        INSERT INTO venues (name, location, metro_id, source, source_id, last_synced_at)
                        VALUES ('Metro', ST_GeogFromText('POINT(-87.6584 41.9497)'), ?, 'ticketmaster', 'tm-metro', ?)
                        RETURNING id
                        """,
                    ).use { ps ->
                        ps.setObject(1, chicagoId)
                        ps.setObject(2, syncedAt)
                        ps.executeQuery().use { rs ->
                            rs.next()
                            tmSynced = rs.getObject(1, UUID::class.java)
                        }
                    }
                conn
                    .prepareStatement(
                        """
                        INSERT INTO venues (name, location, metro_id, source, source_id)
                        VALUES ('Schubas', ST_GeogFromText('POINT(-87.6637 41.9399)'), ?, 'ticketmaster', 'tm-schubas')
                        RETURNING id
                        """,
                    ).use { ps ->
                        ps.setObject(1, chicagoId)
                        ps.executeQuery().use { rs ->
                            rs.next()
                            tmUnsynced = rs.getObject(1, UUID::class.java)
                        }
                    }
                conn
                    .prepareStatement(
                        """
                        INSERT INTO venues (name, location, metro_id, source)
                        VALUES ('Basement', ST_GeogFromText('POINT(-87.68 41.91)'), ?, 'user')
                        """,
                    ).use { ps ->
                        ps.setObject(1, chicagoId)
                        ps.executeUpdate()
                    }
            }

            flyway("latest").migrate()

            DriverManager.getConnection(url, postgres.username, postgres.password).use { conn ->
                val rows = mutableMapOf<UUID, List<Any?>>()
                conn.createStatement().use { st ->
                    st
                        .executeQuery(
                            "SELECT venue_id, source, source_id, license, attribution, raw::text, last_synced_at FROM venue_sources",
                        ).use { rs ->
                            while (rs.next()) {
                                rows[rs.getObject(1, UUID::class.java)] =
                                    listOf(
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getString(6),
                                        rs.getObject(7, OffsetDateTime::class.java),
                                    )
                            }
                        }
                }
                assertEquals(setOf(tmSynced, tmUnsynced), rows.keys)
                assertEquals("ticketmaster", rows.getValue(tmSynced)[0])
                assertEquals("tm-metro", rows.getValue(tmSynced)[1])
                assertEquals("Ticketmaster Terms of Use", rows.getValue(tmSynced)[2])
                assertEquals("Ticketmaster", rows.getValue(tmSynced)[3])
                assertEquals("{}", rows.getValue(tmSynced)[4])
                assertEquals(syncedAt.toInstant(), (rows.getValue(tmSynced)[5] as OffsetDateTime).toInstant())
                assertEquals("tm-schubas", rows.getValue(tmUnsynced)[1])
                assertNotNull(rows.getValue(tmUnsynced)[5])

                conn.createStatement().use { st ->
                    st.executeUpdate(
                        """
                        INSERT INTO venues (name, location, metro_id, source, source_id)
                        SELECT 'Empty Bottle', ST_GeogFromText('POINT(-87.6866 41.9001)'), id, 'osm', 'node/1'
                        FROM metros WHERE slug = 'chicago'
                        """,
                    )
                    st.executeUpdate(
                        """
                        INSERT INTO venues (name, location, metro_id, source, source_id)
                        SELECT 'Hideout', ST_GeogFromText('POINT(-87.6625 41.9138)'), id, 'overture', 'ov-1'
                        FROM metros WHERE slug = 'chicago'
                        """,
                    )
                }
            }
        } finally {
            jdbc.sql("DROP DATABASE IF EXISTS venue_sources_backfill").update()
        }
    }
}
