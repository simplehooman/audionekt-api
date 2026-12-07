# ADR-0002: Backend languages

**Status:** accepted · 2026-12-06

## Decision

Split by job rather than pick one.

- **Core API: Kotlin + Spring Boot.** CRUD-heavy domain (users, friends, venues, shows, listings) with mature tooling for data access, validation, security and migrations. Mirrors the Spring Boot services used at work, so skills transfer both ways.
- **Ingestion and realtime binaries: Go.** Long-running workers and many concurrent WebSocket connections are where goroutines and small static binaries pay off. A contained place to learn Go without betting the core domain on it.

## Data access (recorded 2026-12-07, Phase 0 in practice)

The core API uses plain SQL through Spring's `JdbcClient`, not JPA/Hibernate. Most queries are PostGIS-heavy (radius, containment, distance sort), and hand-written SQL is clearer and easier to tune than mapping spatial types through an ORM. Rules in [database conventions](../conventions/database.md#data-access).

## Consequences

- Two toolchains, two CI paths, two kinds of Docker image. Acceptable for a learning-first project.
- Contracts between services must be explicit: the Postgres schema is owned by the core API; events are defined as versioned message schemas on RabbitMQ.
- Go services read or write Postgres directly only where needed (ingestion writes venues, shows and places); everything else goes through events.
