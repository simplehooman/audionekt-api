# ADR-0007: Data ingestion

**Status:** accepted · 2026-12-06

## Decision

- **Venues and shows:** seeded from the Ticketmaster API for the Chicago metro by the Go ingestion worker on a schedule. Upserts by Ticketmaster ID so reruns are safe; emits `show.created` / `show.updated` to RabbitMQ.
- **DIY shows:** created by users through the core API, never scraped.
- **Location:** the app detects the user's location and snaps to the nearest major metro. Chicago is the only seeded metro at first.
- **Places (studios, record stores, music shops):** seeded from OpenStreetMap and Overture Maps by the ingestion worker, then grown by user submissions and claims. Google Places is ruled out: paid, and its terms restrict storing the data. Recording studios will be the thinnest layer, so user submissions matter most there.

## Consequences

- Ingestion must respect Ticketmaster's rate limits and terms; check both before the first run.
- Seeded data is read-only to users; corrections come from the next sync.
