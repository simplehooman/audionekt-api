# ingestion

**Language:** Go · **Starts:** Phase 1

Scheduled worker that seeds and syncs map data for the Chicago metro: venues and shows from Ticketmaster, places (studios, record stores, music shops) from OpenStreetMap and Overture Maps. Upserts by source ID so reruns are safe, and emits events to RabbitMQ.

See [ADR-0007](../../docs/adr/0007-data-ingestion.md).
