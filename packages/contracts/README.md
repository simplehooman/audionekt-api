# contracts

**Format:** GraphQL SDL and JSON Schema · **Starts:** Phase 2

The shared contracts between services:

- `graphql/`: the BFF's GraphQL schema.
- `events/`: versioned schemas for every RabbitMQ event (e.g. `show.created.v1`).

CI checks contracts for breaking changes. Consumers must be idempotent because RabbitMQ delivers at-least-once. See [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).
