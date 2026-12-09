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
| Martin (vector tiles) | http://localhost:3001 (UI, `/catalog`, TileJSON at `/<source>`) |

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
| `task test:stack` | Smoke-test a running stack (health, arm64/amd64 images, PostGIS, Flyway V1, Martin sources and tiles) |
| `task basemap` | Download the Chicago extract of the pinned Protomaps basemap for Martin (network, ~190 MB; optional) |
| `task gen` | Regenerate the BFF's resolver types, core API client and schema module from `packages/contracts`; commit the result |

Run `task --list` to see them all.

## Map tiles

Martin serves vector tiles at http://localhost:3001, configured by [infra/martin/config.yaml](infra/martin/config.yaml). It logs in as `tiles_reader`, so it can call the `tiles.*` functions and read no table (see [database conventions](docs/conventions/database.md#map-tiles)).

| Source | What | Zoom |
| --- | --- | --- |
| `venues` | Venues with shows in a window (query params `from`, `to`, `genre`, `has_shows`) | 10–16 |
| `places` | Studios, rehearsal spaces, record and instrument stores (query param `category`) | 10–16 |
| `neighborhoods` | Neighborhood boundaries | 8–16 |
| `basemap` | Protomaps basemap, Chicago extract; only after `task basemap` | 0–15 |

The basemap is optional, and `task up` never downloads it. `task basemap` fetches a Chicago extract of a pinned Protomaps daily build into the gitignored `infra/martin/data/`, then restarts Martin. To update it, change `PROTOMAPS_BUILD` in [Taskfile.yml](Taskfile.yml) to a newer key from [builds.json](https://build-metadata.protomaps.dev/builds.json), delete `infra/martin/data/basemap.pmtiles` and rerun. Hosting the basemap on Cloudflare R2 comes with the deploy phase ([ADR-0004](docs/adr/0004-frontend.md)).

To look at tiles:

- **Martin's UI.** Open http://localhost:3001 and pick a source to see it on a map. `/catalog` lists the sources; `/<source>` is its TileJSON (e.g. http://localhost:3001/venues?has_shows=false). A tile is at `/<source>/{z}/{x}/{y}`, e.g. `/venues/12/1050/1521` over the Loop.
- **Maputnik.** Open https://maplibre.org/maputnik/, choose *Data Sources*, and add a *Vector (TileJSON URL)* source such as `http://localhost:3001/venues`. Then add a layer for it. `MARTIN_CORS_ORIGIN_TOOLS` in `.env` allows that origin.

## Conventions

- [Database](docs/conventions/database.md): migrations, keys, naming, geo columns, location fuzzing
- [Core API modules](docs/conventions/modules.md): module boundaries and public APIs

## Docs

- [Architecture decisions](docs/adr/)
- [Roadmap](docs/roadmap.md)
- [Agent instructions](AGENTS.md)
