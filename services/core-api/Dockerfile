# syntax=docker/dockerfile:1
# Multi-stage build. Both base images are multi-arch, so this builds a native
# arm64 image on Apple Silicon and amd64 in CI.
FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
# Maven Central rate-limits shared CI runners (HTTP 429), so Gradle runs get retried with
# backoff. A real build failure fails all attempts the same way.
COPY gradle-retry.sh ./
RUN --mount=type=cache,target=/root/.gradle ./gradle-retry.sh dependencies > /dev/null
COPY src src
RUN --mount=type=cache,target=/root/.gradle ./gradle-retry.sh bootJar \
 && java -Djarmode=tools -jar build/libs/core-api.jar extract --layers --launcher --destination /app

FROM eclipse-temurin:25-jre-noble
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /app/dependencies/ ./
COPY --from=build /app/spring-boot-loader/ ./
COPY --from=build /app/snapshot-dependencies/ ./
COPY --from=build /app/application/ ./
USER ubuntu
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=30s --retries=10 \
  CMD curl -fsS http://127.0.0.1:8080/actuator/health/liveness || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
