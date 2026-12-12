# realtime

**Language:** Go · **Starts:** Phase 4

Holds authenticated WebSocket connections, records presence in Redis, and pushes `notification.created` events from RabbitMQ to the recipient's open sockets on any instance. It never builds, stores or enriches notifications; it only delivers what the core API created. See [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).

## Endpoints

| Path | What |
| --- | --- |
| `GET /ws` | WebSocket upgrade, after the checks below |
| `GET /healthz` | 200 while the process runs |
| `GET /readyz` | 200 when Redis answers, else 503 |

### Handshake

`/ws` upgrades only when, in order:

1. `Origin` exactly matches an entry in `REALTIME_ALLOWED_ORIGINS`. Otherwise **403**.
2. The `AUDIONEKT_SESSION` cookie is present and the core API's `GET /me` accepts it. The service forwards only that cookie, with `X-Audionekt-Client: bff`. A missing or rejected session gets **401**; an unreachable core API gets **503**.

Rejections are plain JSON HTTP responses sent before any upgrade.

## Messages

Every server message is one JSON text frame:

```json
{ "type": "hello", "id": "0d6f4c1e-…", "data": { … } }
```

- `type` names the message.
- `id` is unique per message; clients use it to drop duplicates.
- `data` is always an object.

| `type` | When | `data` |
| --- | --- | --- |
| `hello` | Once, right after connecting | `server_time` (RFC 3339, UTC), `connection_id`, `heartbeat_seconds` |
| `pong` | Reply to a client `{"type":"ping"}` | `{}` |
| `notification` | The core API created a notification for this user | `kind` (e.g. `friend_requested`; expect unknown kinds), `created_at`, `summary` (`actor_id`, `actor_handle`, `show_id`, `show_name`, each optional) |

A `notification`'s `id` is the notification's ID, the same on every redelivery, so clients drop repeats by it. The socket only carries what happens while it is open: after (re)connecting, fetch missed notifications through GraphQL.

Messages carry IDs and safe display fields only, never locations. Clients fetch anything else through GraphQL.

Clients only receive. The one message a client may send is `{"type":"ping"}`; anything else, including binary frames, closes the connection with **1008**. WebSocket protocol pings and pongs are handled automatically.

## Connection limits

| Variable | Default | Effect |
| --- | --- | --- |
| `REALTIME_PING_INTERVAL` | `25s` | Server ping cadence. Each answered ping refreshes presence. |
| `REALTIME_PONG_TIMEOUT` | `10s` | Read deadline: no pong in time closes the socket. |
| `REALTIME_WRITE_TIMEOUT` | `10s` | A write that takes longer counts the client as slow. |
| `REALTIME_SEND_BUFFER` | `32` | Messages queued per connection. When full, the client is slow and is closed with **1013** instead of stalling the service. |
| `REALTIME_MAX_MESSAGE_BYTES` | `4096` | Larger client frames close with **1009**. |
| `REALTIME_PRESENCE_TTL` | `90s` | How long a connection stays present without a heartbeat. Must exceed ping interval plus pong timeout. |
| `REALTIME_SHUTDOWN_TIMEOUT` | `10s` | On SIGTERM, every socket gets **1001** (going away) within this time. |

The other settings are `REALTIME_HTTP_PORT` (default `8095`), `CORE_API_URL`, `REALTIME_SESSION_COOKIE` (default `AUDIONEKT_SESSION`), `REDIS_ADDR`, `REDIS_PASSWORD`, `REALTIME_ALLOWED_ORIGINS` (required) and `REALTIME_LOG_LEVEL`. Logs are `slog` JSON.

## Notification delivery

```
core API --notification.created--> audionekt.events --> realtime.notifications (one queue, every instance)
   --> any instance: validate, PUBLISH user:<user id> on Redis
   --> each instance with that user connected: write to their sockets
```

- **Queue.** Every instance consumes the durable `realtime.notifications` queue, bound to `notification.created` on the `audionekt.events` topic exchange. Each instance declares it, and its dead-letter queue `realtime.notifications.dlq`, on connect. Prefetch is `REALTIME_PREFETCH` (default `32`).
- **Validation.** Each event must match `packages/contracts/events/notification.created.v1.json` (unknown fields, a wrong type or version, or a non-UUID user are rejected). Invalid events are rejected without requeue and land in the DLQ.
- **Fan-out.** A valid event becomes the `notification` message above and is published to the Redis channel `user:<user id>`. Each instance subscribes to the channels of the users connected to it (when their first socket opens, unsubscribing when the last closes) and writes what arrives to their sockets.
- **Acks.** An event is acked only after Redis accepted the publish. If Redis fails, the event is requeued and the consumer reconnects after 2s. An event for a user with no open socket reaches no subscriber and is acked and dropped; they read it through GraphQL later.
- **Reconnects.** If RabbitMQ drops the connection, the consumer reconnects; unacked events go back to the queue (at-least-once, hence the stable `id`).

RabbitMQ settings: `RABBITMQ_HOST` (default `localhost`), `RABBITMQ_PORT` (`5672`), `RABBITMQ_USERNAME` (`audionekt`) and `RABBITMQ_PASSWORD`.

## Presence

Each user has a Redis sorted set, `realtime:presence:<user id>`. Its members are connection IDs, scored by expiry time in Unix milliseconds.

- Connecting adds an entry, and each heartbeat pushes its expiry forward.
- Disconnecting removes the entry.
- Connections from a crashed instance expire on their own.
- The key also carries the TTL, so idle users leave nothing behind.

## Try it

```sh
task up
curl -s -c /tmp/jar -H 'X-Audionekt-Client: bff' -H 'Content-Type: application/json' \
  -d '{"handle":"arun"}' http://localhost:4000/auth/dev-login >/dev/null
# The URL goes first: a bare -H swallows the arguments after it.
websocat ws://localhost:8095/ws -H='Origin: http://localhost:3000' \
  -H="Cookie: AUDIONEKT_SESSION=$(awk '/AUDIONEKT_SESSION/ {print $7}' /tmp/jar)"
# {"type":"hello","id":"…","data":{"server_time":"…","connection_id":"…","heartbeat_seconds":25}}
```

To watch a notification arrive, sign in a second user (`-d '{"handle":"kim"}'`, jar `/tmp/jar2`), open a second `websocat` with that cookie, then send arun a friend request as kim:

```sh
arun=$(curl -s -b /tmp/jar -H 'Content-Type: application/json' -d '{"query":"{ viewer { id } }"}' \
  http://localhost:4000/graphql | jq -r .data.viewer.id)
curl -s -b /tmp/jar2 -H 'Content-Type: application/json' \
  -d "{\"query\":\"mutation { sendFriendRequest(userId: \\\"$arun\\\") { __typename } }\"}" http://localhost:4000/graphql
# arun's socket: {"type":"notification","id":"…","data":{"kind":"friend_requested","created_at":"…","summary":{"actor_id":"…","actor_handle":"kim"}}}
```

`task test:stack` checks the same path end to end.

## Develop

From `services/realtime`, run `go vet ./...`, `golangci-lint run` and `go test -race ./...`. The tests start Redis and RabbitMQ with Testcontainers (the images in `docker-compose.yml`) and fake the core API with `httptest`; they never touch the real stack. The delivery tests run two instances against one broker and one Redis, and check event validation against the JSON schemas in `packages/contracts/events`.
