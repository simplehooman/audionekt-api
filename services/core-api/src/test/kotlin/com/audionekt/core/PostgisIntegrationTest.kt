package com.audionekt.core

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PostgisIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    @Test
    fun `Flyway applied V1 on startup`() {
        val versions =
            jdbc
                .sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")
                .query(String::class.java)
                .list()
        assertEquals("1", versions.firstOrNull())
    }

    @Test
    fun `PostGIS computes geography distances`() {
        // Chicago Theatre to Millennium Park's Cloud Gate: roughly 600 m.
        val meters =
            jdbc
                .sql(
                    """
            SELECT ST_Distance(
                ST_GeogFromText('SRID=4326;POINT(-87.6271 41.8855)'),
                ST_GeogFromText('SRID=4326;POINT(-87.6233 41.8827)'))
            """,
                ).query(Double::class.java)
                .single()
        assertTrue(meters in 400.0..800.0, "distance was $meters m")
    }
}
