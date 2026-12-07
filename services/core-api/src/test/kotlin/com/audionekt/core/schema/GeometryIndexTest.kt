package com.audionekt.core.schema

import com.audionekt.core.IntegrationTest
import com.audionekt.core.places.api.Area
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import javax.sql.DataSource
import kotlin.test.assertTrue

/** The SQL that `Area` filters generate can use the geometry expression indexes (V6). */
class GeometryIndexTest : IntegrationTest() {
    @Autowired
    lateinit var dataSource: DataSource

    private fun plan(sql: String): String =
        dataSource.connection.use { conn ->
            conn.createStatement().use { it.execute("SET enable_seqscan = off") }
            try {
                conn.createStatement().use { st ->
                    st.executeQuery("EXPLAIN $sql").use { rs -> buildString { while (rs.next()) appendLine(rs.getString(1)) } }
                }
            } finally {
                conn.createStatement().use { it.execute("RESET enable_seqscan") }
            }
        }

    private fun inline(
        condition: String,
        params: Map<String, Any>,
    ): String =
        params.entries.fold(condition) { sql, (name, value) ->
            sql.replace(
                ":$name",
                when (value) {
                    is ByteArray -> "'\\x${value.joinToString("") { "%02x".format(it) }}'::bytea"
                    else -> value.toString()
                },
            )
        }

    @Test
    fun `bbox filters use the geometry indexes`() {
        val params = mutableMapOf<String, Any>()
        val condition = Area.Box(-87.7, 41.85, -87.6, 41.95).condition("location", params)
        for (table in listOf("venues", "places")) {
            val plan = plan("SELECT id FROM $table WHERE ${inline(condition, params)}")
            assertTrue("${table}_location_geometry_idx" in plan, plan)
        }
    }

    @Test
    fun `neighborhood boundary filters use the geometry indexes`() {
        val wkb =
            dataSource.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT ST_AsBinary(ST_MakeEnvelope(-87.7, 41.85, -87.6, 41.95, 4326))").use { rs ->
                        rs.next()
                        rs.getBytes(1)
                    }
                }
            }
        val params = mutableMapOf<String, Any>("area_boundary" to wkb)
        val condition = "ST_Intersects(ST_GeomFromWKB(:area_boundary, 4326), location::geometry)"
        for (table in listOf("venues", "places")) {
            val plan = plan("SELECT id FROM $table WHERE ${inline(condition, params)}")
            assertTrue("${table}_location_geometry_idx" in plan, plan)
        }
    }
}
