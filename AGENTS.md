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
| `docs/adr` | Architecture decisions | Markdown | — |

Local infrastructure (Postgres + PostGIS, RabbitMQ, Redis, later Martin) runs via `docker-compose.yml`.

## Running and testing

```sh
task up      # start the local stack
task test    # run all tests
task down    # stop the stack
task reset   # stop and wipe local data
task gen     # generate code from contracts (Phase 2+)
```

All tasks are stubs until Phase 0 implements them.

## Ticket rules

- One ticket = one PR. Reference the issue with `Closes #<n>`.
- A ticket touches one service. Never span two services in one PR.
- Every PR adds or updates tests. CI must be green before merge.
- PRs that touch any of the following get the `human-review` label and are never auto-merged:
  - database migrations
  - authentication or sessions
  - location privacy (fuzzing, disclosure rules)
  - features behind a legal feature flag (DIY shows, gear sales, storefronts)
- Use current stable versions. Every container image must have a native arm64 build.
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

- **No API, tile or event ever exposes an exact private location.** DIY show and gear listing locations are stored as a private exact point plus a public jittered point. Only the public point leaves the core API, except to the owner or an approved counterparty. Enforce this in the core API, never only in a client.
- Secrets never go in the repo. Configuration comes from environment variables; `.env.example` documents them.
- Feature flags are evaluated only in the core API (and the BFF if needed) to stay within LaunchDarkly's free-plan service-connection limit.
- Cross-module calls inside the core API go through module interfaces, never another module's tables.
