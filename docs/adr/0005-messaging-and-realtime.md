# ADR-0005: Messaging and realtime

**Status:** accepted · 2026-12-06

## Decision

RabbitMQ for async events, Redis for cache and fan-out, a Go WebSocket service for anything pushed to the browser. Kafka deferred.

- **RabbitMQ:** domain events between services (`show.created`, `friend.requested`, `listing.price_dropped`). Work-queue semantics fit a small system better than a log.
- **Redis:** hot-read cache (map viewport queries), WebSocket presence, and pub/sub so any realtime instance can push to any connected user.
- **Realtime service (Go):** holds WebSocket connections, consumes RabbitMQ, pushes notifications first and chat later.
- **Kafka:** revisit when there is a real need for a replayable event log, e.g. an activity feed rebuilt from history or analytics streams. Learning it is a goal, so give it a genuine job when it arrives.

## Consequences

Every event gets a versioned schema in `packages/contracts`; consumers must be idempotent because RabbitMQ delivers at-least-once.
