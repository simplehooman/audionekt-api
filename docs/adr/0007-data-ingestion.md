# ADR-0007: Data ingestion

**Status:** accepted · 2026-12-06

## Decision

- **Venues and shows:** venues are seeded for the Chicago metro from OpenStreetMap and Overture Maps (no API key needed) and, when a key is configured, from the Ticketmaster API, merged across sources the same way places are. Shows are posted by users, including verified managers of claimed venues, and synced from Ticketmaster if a key arrives (upserts by Ticketmaster ID so reruns are safe). Emits `show.created` / `show.updated` to RabbitMQ from Phase 4 (see below).
- **DIY shows:** created by users through the core API, never scraped.
- **Location:** the app detects the user's location and snaps to the nearest major metro. Chicago is the only seeded metro at first.
- **Places (studios, record stores, music shops):** seeded from OpenStreetMap and Overture Maps by the ingestion worker, then grown by user submissions and claims. Google Places is ruled out: paid, and its terms restrict storing the data. Recording studios will be the thinnest layer, so user submissions matter most there.
- **Place submissions scope (recorded 2026-12-09):** commercial and public locations only. Home studios are not map places in v1; musicians can list them on their profile instead.

## Show-data pivot (recorded 2026-12-13)

Ticketmaster and SeatGeek developer access (requested in December 2026) are still pending manual review. At the Phase 5 checkpoint (P3-0), the owner decided to pivot show data to two sources:

- **Venues from OpenStreetMap and Overture Maps** (no API key needed), merged across sources via `venue_sources` the same way places are.
- **Shows posted by users, including verified managers of claimed venues** who manage their venue's calendar.

The Ticketmaster ingestion code stays in place and switches on if a key arrives. See [docs/roadmap.md](../roadmap.md#open-risks-and-decisions).

## Event emission timing (recorded 2026-12-07)

In Phase 1 ingestion writes to Postgres only. Emitting `show.created` / `show.updated` to RabbitMQ starts in Phase 4, when the realtime service exists to consume them; this matches the [roadmap](../roadmap.md), which introduces RabbitMQ in Phase 4.

## Consequences

- Ingestion must respect Ticketmaster's rate limits and terms; check both before the first run.
- Seeded data is read-only to regular users; corrections come from the next sync, except for claimed venues and places whose managers can update allowed fields (ingestion never overwrites fields on Ticketmaster-backed or claimed venues).
