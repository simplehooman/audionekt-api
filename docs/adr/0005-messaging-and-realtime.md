# ADR-0005: Messaging and realtime

**Status:** accepted · 2026-12-06

## Decision

RabbitMQ for async events, Redis for cache and fan-out, a Go WebSocket service for anything pushed to the browser. Kafka deferred.

- **RabbitMQ:** domain events between services (`show.created`, `friend.requested`, `listing.price_dropped`). Work-queue semantics fit a small system better than a log.
- **Redis:** hot-read cache (map viewport queries), WebSocket presence, and pub/sub so any realtime instance can push to any connected user.
- **Realtime service (Go):** holds WebSocket connections, consumes RabbitMQ, pushes notifications first and chat later.
- **Kafka:** revisit when there is a real need for a replayable event log, e.g. an activity feed rebuilt from history or analytics streams. Learning it is a goal, so give it a genuine job when it arrives.

## Notifications (recorded 2026-12-11, Phase 4)

- **The core API owns notifications.** A `notifications` module stores them in Postgres, so a user who was offline sees them on next login, and publishes `notification.created` after each insert.
- **The realtime service is a delivery pipe only.** It consumes `notification.created` and pushes it to the user's open sockets. It never builds, stores or enriches a notification.
- **Payloads never contain locations or private data.** A notification carries IDs and safe display fields only (actor handle, show name). The client fetches details through GraphQL, where visibility rules (blocks, flags, location fuzzing) apply.

## Event plumbing (recorded 2026-12-11, Phase 4)

- **One topic exchange, `audionekt.events`.** The event type is the routing key (`notification.created`, `show.updated`, ...).
- **Each consumer declares its own durable queue plus a dead-letter queue** (e.g. `realtime.notifications` and `realtime.notifications.dlq`). Producers never declare consumer queues.
- **One envelope for every event:** `id` (UUID), `type`, `version`, `occurred_at`, `producer`, `data`. Schemas live in `packages/contracts/events/`.
- **Producers use a transactional outbox,** so the event is written in the same transaction as the change and a crash can't lose it:
  - core API: Spring Modulith's event publication registry (JDBC) with AMQP externalization;
  - ingestion: an `ingestion_outbox` table written with the show upsert, plus a relay that publishes with publisher confirms.
- **Consumers are idempotent:** they record processed event IDs (`processed_events` in the core API) and ignore repeats, because RabbitMQ delivers at least once.

## Realtime auth (recorded 2026-12-11, Phase 4)

- The browser connects to the realtime service directly; the BFF is not in the WebSocket path.
- During the WebSocket handshake, realtime checks the `Origin` header against an allow-list and validates the session cookie by calling the core API's `GET /me` with it. Anything else is rejected before the upgrade.
- After connecting (or reconnecting), the client fetches missed notifications through GraphQL; the socket carries only what happens while it is open.

## Consequences

Every event gets a versioned schema in `packages/contracts`; consumers must be idempotent because RabbitMQ delivers at-least-once.
