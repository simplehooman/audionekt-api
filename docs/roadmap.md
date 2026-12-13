# Roadmap

The API layer is built first and alone. No frontend work starts until the Brytemode Advisor is deployed with remote MCP that Devin can use (tracked as the gate track in `simplehooman/brytemode-advisor`); Phase 5 is not released until that gate closes. Each technology enters in the phase that first needs it.

| Phase | Ships | Tech introduced |
| --- | --- | --- |
| 0. Foundation | Monorepo, Compose stack (Postgres, RabbitMQ, Redis), core API skeleton, CI | Docker, Postgres + PostGIS, Kotlin/Spring Boot, GitHub Actions |
| 1. Data | Ticketmaster, OSM and Overture ingestion for Chicago; venue, show and place APIs with geo queries | Go (ingestion), PostGIS spatial queries |
| 2. GraphQL and tiles | BFF schema over the core API; Martin serving data layers; PMTiles basemap on R2 | Apollo Server, Martin, PMTiles |
| 3. Social API | Discord/Twitch sign-in, profiles, friends, DIY shows, place submissions and claims, saved items | OAuth2, fuzzed locations, LaunchDarkly flags |
| 4. Realtime | Notifications over WebSocket: friend requests, upcoming shows. Then the whole API stack moves onto a local Kubernetes cluster | RabbitMQ, Redis, Go WebSocket service, kind/k3d, Helm or Kustomize, Tilt |
| **Gate** | **Brytemode Advisor deployed with remote MCP that Devin can use** (gate track in `simplehooman/brytemode-advisor`; Phase 5 is not released until this gate closes) | |
| 5. Frontend (separate repo) | App shell, map, events, discover and social UI, built against the finished API | Next.js, Apollo Client, MapLibre, Brytemode |
| 6. Credits | Verified credits graph | Discord connections data |
| 7. Gear | Marketplace listings, price-drop alerts | Search indexing (TBD) |
| 8. Chat | Friend-to-friend messaging | Realtime service extended |
| 9. Deploy and scale | First public deploy on AWS (k3s on EC2), the final step; Kafka as a learning step | k3s on EC2, Vercel, Cloudflare, Kafka |
| 10. Service mesh (optional) | Learning step, never blocking: Istio in ambient mode on the local cluster first. mTLS between services; an AuthorizationPolicy so core-api accepts calls only from the BFF and realtime identities (health checks excepted, via a waypoint); traffic graph in Kiali; a canary rollout of the BFF. Then decide whether it earns its memory cost on the production node | Istio (ambient), Kiali |

**Testing without a UI:** Apollo Sandbox for GraphQL, Postman collections for REST and auth flows, Maputnik to inspect Martin's tiles, and integration tests against the Compose stack.

## Open risks and decisions

**Show-data pivot (decided 2026-12-13, Phase 5 checkpoint):** Ticketmaster and SeatGeek developer access (requested in December 2026) are still pending manual review. Rather than blocking on external API keys, show data now comes from two sources:

- **Venues from OSM and Overture:** seeded by the ingestion worker with no API key required, merged across sources the same way places are.
- **Shows posted by users, including verified managers of claimed venues:** people who run a venue claim it and post its calendar, alongside existing user-created shows (P3-6/P3-7).

The Ticketmaster ingestion code stays in place and switches on automatically if a key arrives.

## Building with Devin

Devin builds autonomously. The owner sets architecture and drafts tickets with Claude, hands them to Devin, and reviews only the human-owned lanes; CI decides everything else.

**Rules**

- One ticket = one PR, one service per ticket, acceptance criteria and the test that proves it.
- Every PR adds or updates tests; CI must be green before merge.
- Compose plus seed data, so Devin can run the stack and verify its own change.

**Autonomy and guardrails**

- **CI is the reviewer:** tests, lint, type checks, coverage gates and GraphQL/event contract checks must pass; branch protection blocks merges otherwise.
- **Auto-merge on green** for low-risk work: new endpoints, tests, ingestion mappers, refactors.
- **Human-only lanes (`human-review`):** DB migrations, auth, location privacy and anything behind a legal flag.
- **Queued tickets with dependencies:** Devin picks up the next ticket when the previous one merges.
- **Demo checkpoint per phase:** the owner verifies the slice works end to end before the next phase's tickets are released.

**Ticket workflow**

1. Owner and Claude draft the phase's tickets as GitHub issues: service, acceptance criteria, the test that proves it, dependencies.
2. Owner hands tickets to Devin.
3. Devin's results, questions and blockers come back to Claude for the next round of tickets or fixes.
