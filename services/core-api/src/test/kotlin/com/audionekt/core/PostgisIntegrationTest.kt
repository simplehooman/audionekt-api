package com.audionekt.core

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PostgisIntegrationTest : IntegrationTest() {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcClient

    @Test
    fun `health is UP against real Postgres`() {
        mockMvc.get("/actuator/health").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("UP") }
            jsonPath("$.components.db.status") { value("UP") }
        }
    }

    @Test
    fun `Flyway applied V1 on startup`() {
        val versions =
            jdbc
                .sql("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank")
                .query(String::class.java)
                .list()
        assertEquals(listOf("1"), versions)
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
