# core-api

**Language:** Kotlin + Spring Boot · **Starts:** Phase 0

The modular-monolith core of Audionekt. Owns the domain (users, social, places, events, listings), the Postgres schema and its Flyway migrations, auth sessions, feature-flag evaluation, and location-privacy enforcement.

Modules talk to each other only through public module interfaces. See [ADR-0001](../../docs/adr/0001-architecture.md), [ADR-0002](../../docs/adr/0002-backend-languages.md) and [ADR-0003](../../docs/adr/0003-data-store-and-model.md).

Empty until tickets P0-2 through P0-5.
