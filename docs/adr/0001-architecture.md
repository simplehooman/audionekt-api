# ADR-0001: Architecture shape

**Status:** accepted · 2026-12-06

## Decision

A modular-monolith core API, two separate binaries for ingestion and realtime, and a GraphQL BFF in front of it all.

```mermaid
flowchart TB
  web[Web app<br/>Next.js · Apollo · MapLibre]
  tiles[Map tiles<br/>R2 basemap + Martin]
  bff[GraphQL BFF<br/>Apollo Server]
  rt[Realtime · Go<br/>WebSockets]
  redis[(Redis)]
  tm[Ticketmaster / OSM / Overture]
  ing[Ingestion · Go]
  core[Core API<br/>Kotlin + Spring Boot]
  mq[(RabbitMQ)]
  pg[(Postgres + PostGIS)]

  web --> tiles
  web --> bff
  web -- WebSocket --> rt
  rt --> redis
  bff --> core
  core --> pg
  core --> mq
  mq --> rt
  tm --> ing
  ing --> pg
  ing --> mq
```

The browser talks only to the BFF, the realtime socket and the tile store; services share state through Postgres and RabbitMQ.

- **Why not full microservices:** service boundaries without the operational cost. Only workloads with a different runtime profile (scheduled sync, long-lived sockets) get their own binary.
- **Core API modules:** users, social, places, events, listings, each with strict package boundaries so any one can be split out later.
- **BFF:** a standalone TypeScript service on Apollo Server, separate from Next.js. Owns the GraphQL schema the UI consumes, aggregates calls to the core API, and publishes the schema the frontend repo runs codegen against. Kept separate for clean service boundaries and a future mobile client, not for scale.

## Consequences

Cross-module calls inside the core API go through module interfaces, never another module's tables.
