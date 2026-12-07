package com.audionekt.core

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class MigrationBaselineTest {
    private val migrations =
        Flyway
            .configure()
            .dataSource("jdbc:h2:mem:migrations;DB_CLOSE_DELAY=-1", "sa", "")
            .locations("classpath:db/migration")
            .load()
            .info()
            .all()

    @Test
    fun `V1 is the only migration and enables extensions`() {
        assertEquals(listOf("1"), migrations.map { it.version.version })
        assertEquals("enable extensions", migrations.single().description)
    }

    @Test
    fun `V1 enables postgis and pgcrypto and creates no tables`() {
        val sql =
            javaClass
                .getResource("/db/migration/V1__enable_extensions.sql")!!
                .readText()
                .lines()
                .filterNot { it.trimStart().startsWith("--") || it.isBlank() }
        assertEquals(
            listOf(
                "CREATE EXTENSION IF NOT EXISTS postgis;",
                "CREATE EXTENSION IF NOT EXISTS pgcrypto;",
            ),
            sql,
        )
    }
}
