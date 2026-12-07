# ingestion

**Language:** Go · **Starts:** Phase 1

Scheduled worker that seeds and syncs map data for the Chicago metro: venues and shows from Ticketmaster, places (studios, record stores, music shops) from OpenStreetMap and Overture Maps. Upserts by source ID so reruns are safe.

In Phase 1 ingestion writes to Postgres only. Emitting `show.created` / `show.updated` to RabbitMQ starts in Phase 4, when the realtime service exists to consume them ([ADR-0007](../../docs/adr/0007-data-ingestion.md#event-emission-timing-recorded-2026-12-07)).

See [ADR-0007](../../docs/adr/0007-data-ingestion.md).
