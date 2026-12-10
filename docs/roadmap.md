# Roadmap

The API layer is built first and alone. No frontend work starts until the Brytemode Advisor is complete; that is the gate between Phase 4 and Phase 5. Each technology enters in the phase that first needs it.

| Phase | Ships | Tech introduced |
| --- | --- | --- |
| 0. Foundation | Monorepo, Compose stack (Postgres, RabbitMQ, Redis), core API skeleton, CI | Docker, Postgres + PostGIS, Kotlin/Spring Boot, GitHub Actions |
| 1. Data | Ticketmaster, OSM and Overture ingestion for Chicago; venue, show and place APIs with geo queries | Go (ingestion), PostGIS spatial queries |
| 2. GraphQL and tiles | BFF schema over the core API; Martin serving data layers; PMTiles basemap on R2 | Apollo Server, Martin, PMTiles |
| 3. Social API | Discord/Twitch sign-in, profiles, friends, DIY shows, place submissions and claims, saved items | OAuth2, fuzzed locations, LaunchDarkly flags |
| 4. Realtime | Notifications over WebSocket: friend requests, upcoming shows. Then the whole API stack moves onto a local Kubernetes cluster | RabbitMQ, Redis, Go WebSocket service, kind/k3d, Helm or Kustomize, Tilt |
| **Gate** | **Brytemode Advisor complete** | |
| 5. Frontend (separate repo) | App shell, map, events, discover and social UI, built against the finished API | Next.js, Apollo Client, MapLibre, Brytemode |
| 6. Credits | Verified credits graph | Discord connections data |
| 7. Gear | Marketplace listings, price-drop alerts | Search indexing (TBD) |
| 8. Chat | Friend-to-friend messaging | Realtime service extended |
| 9. Deploy and scale | First public deploy on AWS (k3s on EC2), the final step; Kafka as a learning step | k3s on EC2, Vercel, Cloudflare, Kafka |
| 10. Service mesh (optional) | Learning step, never blocking: Istio in ambient mode on the local cluster first. mTLS between services; an AuthorizationPolicy so core-api accepts calls only from the BFF and realtime identities (health checks excepted, via a waypoint); traffic graph in Kiali; a canary rollout of the BFF. Then decide whether it earns its memory cost on the production node | Istio (ambient), Kiali |

**Testing without a UI:** Apollo Sandbox for GraphQL, Postman collections for REST and auth flows, Maputnik to inspect Martin's tiles, and integration tests against the Compose stack.

## Open risks

**Show-data API access (recorded 2026-12-09):** Ticketmaster and SeatGeek developer access were both requested in December 2026 and are pending manual review, so neither key is guaranteed. Until a key is approved, seeded shows come from fixtures only.

**Checkpoint at the start of Phase 5:** if neither Ticketmaster nor SeatGeek has been approved, the owner decides on a pivot for show data. Options:

- Shows posted by users at known venues (built in Phase 3, P3-6/P3-7).
- Venue claims, so venues post their own calendars.
- Venues sourced from OSM and Overture, which require no API key.
- Other event sources.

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
