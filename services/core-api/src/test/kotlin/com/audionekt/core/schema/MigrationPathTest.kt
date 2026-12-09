package com.audionekt.core.schema

import com.audionekt.core.IntegrationTest
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.postgresql.PostgreSQLContainer
import kotlin.test.assertEquals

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
}
