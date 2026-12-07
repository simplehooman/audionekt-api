# realtime

**Language:** Go · **Starts:** Phase 4

Holds WebSocket connections, consumes domain events from RabbitMQ and pushes them to connected users: notifications first, chat later. Uses Redis for presence and pub/sub across instances, and validates the same session tokens the core API issues.

See [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).
