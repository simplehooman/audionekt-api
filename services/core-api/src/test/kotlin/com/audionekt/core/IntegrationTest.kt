package com.audionekt.core

import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.rabbitmq.RabbitMQContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path

/**
 * Base class for tests that boot the full app against a real Postgres + PostGIS and RabbitMQ
 * (Testcontainers). Postgres is built from `infra/postgres`, the same multi-arch image `task up`
 * runs; RabbitMQ uses Compose's image. Both are shared by every test class that reuses the same
 * Spring context.
 */
@SpringBootTest(properties = ["spring.flyway.placeholders.[tiles_db_password]=${IntegrationTest.TILES_DB_PASSWORD}"])
@AutoConfigureMockMvc
@Import(IntegrationTest.Containers::class)
abstract class IntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    class Containers {
        @Bean
        @ServiceConnection
        fun postgres(): PostgreSQLContainer = PostgreSQLContainer(postgisImage)

        @Bean
        @ServiceConnection
        fun rabbitmq(): RabbitMQContainer = RabbitMQContainer(RABBITMQ_IMAGE)
    }

    companion object {
        /** The tiles_reader role's password in tests. */
        const val TILES_DB_PASSWORD = "tiles-reader-test"

        /** Same broker image as `docker-compose.yml`. */
        const val RABBITMQ_IMAGE = "rabbitmq:4.4-management"

        val postgisImage: DockerImageName by lazy {
            val dir =
                requireNotNull(System.getProperty("audionekt.postgis.dockerfile-dir")) {
                    "audionekt.postgis.dockerfile-dir is not set (configured in build.gradle.kts)"
                }
            val tag =
                ImageFromDockerfile("audionekt/postgis-test", false)
                    .withFileFromPath(".", Path.of(dir))
                    // Reuse a cached base image instead of re-resolving it against Docker Hub on every run.
                    .withBuildImageCmdModifier { it.withPull(false) }
                    .get()
            DockerImageName.parse(tag).asCompatibleSubstituteFor("postgres")
        }
    }
}
