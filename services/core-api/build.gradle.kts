import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.springframework.boot.gradle.plugin.SpringBootPlugin

plugins {
    id("org.springframework.boot") version "4.2.0"
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.spring") version "2.5.0"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
}

group = "com.audionekt"
version = "0.0.1-SNAPSHOT"

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

repositories {
    mavenCentral()
}

val springModulithVersion = "2.2.0"

dependencies {
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    implementation(platform("org.springframework.modulith:spring-modulith-bom:$springModulithVersion"))
    implementation("org.springframework.modulith:spring-modulith-api")
    // Event publication registry (transactional outbox, JDBC) and its externalization to RabbitMQ.
    implementation("org.springframework.modulith:spring-modulith-starter-jdbc")
    implementation("org.springframework.modulith:spring-modulith-events-amqp")
    implementation("org.springframework.boot:spring-boot-starter-rabbitmq")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    implementation("org.springframework.boot:spring-boot-starter-session-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    constraints {
        // Boot 4.2 manages Flyway 12.11; pin the current Flyway release.
        implementation("org.flywaydb:flyway-core:13.13.0")
        implementation("org.flywaydb:flyway-database-postgresql:13.13.0")
    }
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-api:3.2.1")
    implementation("com.launchdarkly:launchdarkly-java-server-sdk:7.20.0")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation(platform(SpringBootPlugin.BOM_COORDINATES))
    testImplementation(platform("org.springframework.modulith:spring-modulith-bom:$springModulithVersion"))
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-rabbitmq")
    testImplementation("org.testcontainers:testcontainers-toxiproxy")
    testImplementation("com.networknt:json-schema-validator:3.0.9")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val openApiSpec = rootDir.resolve("../../packages/contracts/openapi/core-api.json").canonicalFile

tasks.withType<Test> {
    useJUnitPlatform()
    // Integration tests build the same PostGIS image the local stack uses.
    systemProperty("audionekt.postgis.dockerfile-dir", rootDir.resolve("../../infra/postgres").canonicalPath)
    // OpenApiContractTest compares the served spec with the committed one.
    systemProperty("audionekt.openapi.file", openApiSpec.path)
    // Event tests validate published messages against the contracts' JSON Schemas.
    systemProperty("audionekt.events.schema-dir", rootDir.resolve("../../packages/contracts/events").canonicalPath)
}

tasks.test {
    inputs.files(openApiSpec).optional().withPropertyName("openApiSpec")
}

tasks.register<Test>("updateOpenApi") {
    description = "Rewrites packages/contracts/openapi/core-api.json from the app's /v3/api-docs."
    group = "documentation"
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("com.audionekt.core.OpenApiContractTest") }
    systemProperty("audionekt.openapi.update", "true")
    outputs.upToDateWhen { false }
}

tasks.bootJar {
    archiveFileName = "core-api.jar"
}

tasks.jar {
    enabled = false
}

ktlint {
    version = "1.8.0"
}

// Coverage gate. CI sets the threshold (see .github/workflows/core-api.yml); local runs only report.
val minLineCoverage = providers.gradleProperty("coverage.minLine").map(String::toInt)

kover {
    reports {
        verify {
            rule("line coverage") {
                disabled = !minLineCoverage.isPresent
                minBound(minLineCoverage.orElse(0))
            }
        }
    }
}
