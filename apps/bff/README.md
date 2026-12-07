# bff

**Language:** TypeScript + Apollo Server · **Starts:** Phase 2

Backend-for-frontend. Owns the GraphQL schema the UI consumes and aggregates calls to the core API. Publishes its schema so the separate frontend repo can generate types. Private or per-user data goes through here, never through map tiles.

See [ADR-0001](../../docs/adr/0001-architecture.md) and [ADR-0004](../../docs/adr/0004-frontend.md).
