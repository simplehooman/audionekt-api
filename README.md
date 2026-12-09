# Audionekt API

Audionekt is a social network for local musicians, built around a map of their scene: venues and shows, studios, record stores and music shops, plus DIY shows and friends. Chicago is the first metro.

This repo holds the API layer: a Kotlin/Spring Boot core API, Go services for ingestion and realtime, and a GraphQL BFF. The frontend lives in a separate repo and starts only after the API phases are done.

## Status

Phase 0 (foundation) is in place: the local stack runs in Docker Compose, and the core API boots against it with Flyway migrations, module boundaries, integration tests and CI. Domain features start in Phase 1. See [docs/roadmap.md](docs/roadmap.md).

## Prerequisites

- [Docker Desktop](https://www.docker.com/products/docker-desktop/) or [OrbStack](https://orbstack.dev). Every image builds natively for arm64 (Apple Silicon) and amd64.
- [Task](https://taskfile.dev) 3.x (`brew install go-task`)
- JDK 25 (current LTS), e.g. `brew install --cask temurin@25`. Gradle downloads itself through the wrapper.
- Go 1.27 (`brew install go`) for the ingestion service
- Node 26 (current LTS) and pnpm 12 (`brew install node pnpm`) for the BFF

## Quick start

```sh
git clone https://github.com/simplehooman/audionekt-api.git
cd audionekt-api
task up                                    # build and start the stack; waits until everything is healthy
curl -s localhost:8080/actuator/health     # {"status":"UP", ...}
task test                                  # core API, ingestion and BFF tests, prints core API coverage
```

`task up` creates `.env` from [.env.example](.env.example) on first run. The defaults are for local development only; change ports there if they clash with something already running.

| Service | Local address |
| --- | --- |
| Core API | http://localhost:8080 (`/actuator/health`) |
| Ingestion | http://localhost:8090 (`/healthz`) |
| GraphQL BFF | http://localhost:4000/graphql (Apollo Sandbox in a browser; `/healthz`) |
| Postgres + PostGIS | `localhost:5432`, database/user/password `audionekt` |
| RabbitMQ | `localhost:5672`; management UI http://localhost:15672 |
| Redis | `localhost:6379`, password `audionekt` |

## Taskfile commands

| Command | What it does |
| --- | --- |
| `task up` | Build images and start Postgres/PostGIS, RabbitMQ, Redis, the core API and ingestion. Waits for healthchecks, including ingestion's first-start seed from committed fixtures (`INGEST_MODE=fixtures`, no keys or network needed; see [services/ingestion/README.md](services/ingestion/README.md#fixtures-vs-live)) |
| `task down` | Stop the stack, keeping data |
| `task reset` | Stop the stack and delete its volumes (fresh database on the next `task up`) |
| `task test` | `task test:core-api`, `task test:ingestion`, then `task test:bff` (Testcontainers; need Docker running, not the stack) |
| `task test:core-api` | Core API unit and integration tests plus a Kover coverage summary |
| `task test:ingestion` | Ingestion `go test -race ./...`, migrating a Testcontainers Postgres with the core API's Flyway migrations |
| `task test:bff` | BFF ESLint, `tsc --noEmit` and Vitest (no Docker needed) |
| `task ingest -- <source>` | Run one ingestion sync against the running stack (`noop` is a test source) |
| `task ingest:live` | Run every live source once (Ticketmaster, OSM, Overture, Chicago community areas). Needs network; Ticketmaster needs `TICKETMASTER_API_KEY` in `.env` |
| `task test:stack` | Smoke-test a running stack (health, arm64/amd64 images, PostGIS, Flyway V1) |
| `task gen` | Regenerate the BFF's resolver types, core API client and schema module from `packages/contracts`; commit the result |

Run `task --list` to see them all.

## Conventions

- [Database](docs/conventions/database.md): migrations, keys, naming, geo columns, location fuzzing
- [Core API modules](docs/conventions/modules.md): module boundaries and public APIs

## Docs

- [Architecture decisions](docs/adr/)
- [Roadmap](docs/roadmap.md)
- [Agent instructions](AGENTS.md)
