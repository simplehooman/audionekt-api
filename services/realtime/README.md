# realtime

**Language:** Go · **Starts:** Phase 4

Holds authenticated WebSocket connections and records presence in Redis. Event delivery (notifications from RabbitMQ) comes in P4-8; this service never builds notifications itself, it only delivers what the core API created. See [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).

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
websocat -H "Origin: http://localhost:3000" \
  -H "Cookie: AUDIONEKT_SESSION=$(awk '/AUDIONEKT_SESSION/ {print $7}' /tmp/jar)" \
  ws://localhost:8095/ws
# {"type":"hello","id":"…","data":{"server_time":"…","connection_id":"…","heartbeat_seconds":25}}
```

## Develop

From `services/realtime`, run `go vet ./...`, `golangci-lint run` and `go test -race ./...`. The tests start Redis with Testcontainers (the image in `docker-compose.yml`) and fake the core API with `httptest`; they never touch the real stack.
