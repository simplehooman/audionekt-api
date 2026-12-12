# Agent instructions

This file is the source of truth for coding agents (Devin, Claude Code) working in this repo. Read it, and the ADRs in `docs/adr/`, before starting any ticket.

## Repo layout

| Path | Owns | Language | Phase |
| --- | --- | --- | --- |
| `services/core-api` | Domain logic, persistence, migrations, auth sessions, feature-flag evaluation | Kotlin + Spring Boot | 0 |
| `services/ingestion` | Scheduled sync from Ticketmaster, OpenStreetMap, Overture | Go | 1 |
| `apps/bff` | GraphQL schema the UI consumes; aggregates core API calls | TypeScript + Apollo Server | 2 |
| `packages/contracts` | GraphQL schema and versioned event schemas | GraphQL / JSON Schema | 2 |
| `services/realtime` | WebSocket connections, notifications, later chat | Go | 4 |
| `infra` | Local infrastructure images and config (`infra/postgres`: Postgres + PostGIS; `infra/martin`: Martin vector tiles) and stack smoke tests | Dockerfile / shell | 0 |
| `docs/adr` | Architecture decisions | Markdown | — |
| `docs/conventions` | Database and core API module conventions | Markdown | — |

Local infrastructure (Postgres + PostGIS, RabbitMQ, Redis, Martin) and the core API run via `docker-compose.yml`, configured by `.env` (copied from `.env.example`).

Inside the core API (`com.audionekt.core`), the top-level modules are `users`, `social`, `places`, `events`, `listings` and `notifications`. Each one exposes only its `api` package; `ModularityTest` fails the build on any other cross-module access. See `docs/conventions/modules.md`. Migrations live in `services/core-api/src/main/resources/db/migration` (Flyway); see `docs/conventions/database.md`.

## Running and testing

Prerequisites: Docker (or OrbStack), Task, JDK 25, Go 1.27, Node 26 with pnpm 12.

```sh
task up          # build and start the local stack, wait until healthy
task test        # core API, ingestion, realtime and BFF tests (Testcontainers); core API coverage summary
task ingest -- <source>  # run one ingestion sync against the running stack (fixtures by default)
task ingest:live         # run every live source once (network; TICKETMASTER_API_KEY in .env)
task test:stack  # smoke-test the running stack
task basemap     # download the Chicago Protomaps basemap for Martin (network; optional)
task down        # stop the stack
task reset       # stop and wipe local data
task gen         # regenerate the BFF's code from packages/contracts (commit the result)
```

Core API only, from `services/core-api`: `./gradlew ktlintCheck` (lint), `./gradlew ktlintFormat` (fix formatting), `./gradlew test`.

The core API's OpenAPI spec is committed as `packages/contracts/openapi/core-api.json` (the BFF generates its client from it). `OpenApiContractTest` fails `./gradlew test` when it differs from what the app serves at `/v3/api-docs`; after changing an endpoint, regenerate it from `services/core-api` with `./gradlew updateOpenApi` and commit the result.

Ingestion runs in `INGEST_MODE=fixtures` by default: every source reads `services/ingestion/fixtures`, and a fresh `task up` seeds the database from them with no keys or network. `INGEST_MODE=live` uses the real sources on a schedule; the Ticketmaster key goes in `.env` as `TICKETMASTER_API_KEY`. Tests and CI never call live sources. See `services/ingestion/README.md`.

Ingestion only, from `services/ingestion`: `go vet ./...`, `golangci-lint run`, `go test -race ./...`. Ingestion tests that need Postgres use `internal/testdb`, which builds `infra/postgres` and applies the core API's migrations with the `flyway/flyway` image at core-api's pinned version; never copy the schema into Go.

Realtime only, from `services/realtime`: `go vet ./...`, `golangci-lint run`, `go test -race ./...` (Testcontainers Redis and RabbitMQ, and a fake core API). See `services/realtime/README.md`.

BFF only, from `apps/bff`: `pnpm lint` (ESLint and `tsc --noEmit`), `pnpm test` (Vitest), `pnpm gen` (same as `task gen`). TypeScript packages share one pnpm workspace and lockfile at the repo root (`pnpm-workspace.yaml`); run `pnpm install` there. The BFF implements `packages/contracts/graphql/schema.graphql` and calls the core API through a client typed from `packages/contracts/openapi/core-api.json`; everything under `apps/bff/src/generated` comes from `task gen` and is committed, so rerun it after either contract changes. Its tests run against a fake core API on a local port, never the real stack. See `apps/bff/README.md`.

Tests are required for every change:
- Unit tests sit next to the code under `src/test`.
- Any test that boots the Spring context extends `IntegrationTest`, which runs the app against a Testcontainers Postgres built from `infra/postgres`. There is no in-memory database; don't add one.
- New modules must keep `ModularityTest` green.

CI (`.github/workflows/core-api.yml`) runs `core-api / lint`, `core-api / build and test` (including the coverage gate) and `core-api / image build (amd64|arm64)` whenever a PR touches the core API or `packages/contracts/openapi`. `.github/workflows/ingestion.yml` does the same for ingestion: `ingestion / lint` (`go vet`, `golangci-lint`), `ingestion / test` (`go test -race`) and `ingestion / image build (amd64|arm64)` on native runners. `.github/workflows/realtime.yml` mirrors it for realtime (`realtime / lint`, `realtime / test`, `realtime / image build (amd64|arm64)`), also triggered by `packages/contracts/events`. Otherwise those jobs are skipped. `.github/workflows/contracts.yml` runs `contracts / graphql schema` (SDL validates, everything described) and `contracts / graphql breaking changes` (GraphQL Inspector against the base branch; breaking changes need the `breaking-change` label) when a PR touches `packages/contracts`; see `packages/contracts/README.md`. `.github/workflows/bff.yml` runs `bff / lint` (ESLint, `tsc --noEmit`), `bff / codegen up to date` (`task gen` must leave no diff), `bff / test` (Vitest) and `bff / image build (amd64|arm64)` on native runners when a PR touches `apps/bff`, `packages/contracts` or the pnpm workspace files.

## Ticket rules

- One ticket = one PR. Reference the issue with `Closes #<n>`.
- A ticket touches one service. Never span two services in one PR. A BFF ticket updates `packages/contracts/graphql/schema.graphql` for the slice it implements.
- Every PR adds or updates tests (see "Running and testing"). CI must be green before merge.
- PRs that touch any of the following get the `human-review` label and are never auto-merged:
  - database migrations
  - authentication or sessions
  - location privacy (fuzzing, disclosure rules)
  - features behind a legal feature flag (DIY shows, gear sales, storefronts)
- `human-review` PRs are reviewed and merged one at a time by the owner. Never stack one on another PR, and never squash-merge one into another PR's branch; each targets `main` on its own.
- Use current stable versions. Every container image must have a native arm64 build.
- Document every hand-written type (and its properties/fields) in the language's doc format: KDoc in Kotlin (`services/core-api/AGENTS.md`), JSDoc in TypeScript (`apps/bff/AGENTS.md`), and godoc in Go (`services/ingestion/AGENTS.md`).
- If a ticket conflicts with an ADR, stop and ask instead of guessing.

## Phases and follow-ups

- Work through the open tickets of the current phase, respecting their "Depends on" order. Do not create tickets for later phases; the owner writes those after reviewing each phase.
- When the last ticket of a phase merges, post a **phase summary** as a comment on that phase's "definition of done" issue:
  - what was built, with links to the PRs
  - any deviation from the ADRs, and why
  - anything you were unsure about or had to assume
  - known gaps or risks for the next phase
- Bugs, tech debt or missing pieces you discover along the way go in a new issue labeled `follow-up`. Do not fix them off-ticket inside an unrelated PR.

## Hard rules

- **No API, tile, event, notification or WebSocket message ever exposes an exact private location.** DIY show and gear listing locations are stored as a private exact point plus a public jittered point. Only the public point leaves the core API, except to the owner or an approved counterparty. Enforce this in the core API, never only in a client.
- Secrets never go in the repo. Configuration comes from environment variables; `.env.example` documents them.
- Feature flags are evaluated only in the core API (and the BFF if needed) to stay within LaunchDarkly's free-plan service-connection limit.
- Cross-module calls inside the core API go through module interfaces, never another module's tables.
