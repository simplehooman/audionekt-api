# ingestion

**Language:** Go · **Starts:** Phase 1

Scheduled worker that seeds and syncs map data for the Chicago metro: venues and shows from Ticketmaster, places (studios, record stores, music shops) from OpenStreetMap and Overture Maps. Upserts by source ID so reruns are safe.

In Phase 1 ingestion writes to Postgres only. Emitting `show.created` / `show.updated` to RabbitMQ starts in Phase 4, when the realtime service exists to consume them ([ADR-0007](../../docs/adr/0007-data-ingestion.md#event-emission-timing-recorded-2026-12-07)).

See [ADR-0007](../../docs/adr/0007-data-ingestion.md).

## Commands

One binary, `ingestion`:

| Command | What it does |
| --- | --- |
| `serve` | Serves `/healthz` (checks Postgres) on `INGEST_HTTP_PORT` and runs each of `INGEST_SOURCES` at start-up and then every `INGEST_INTERVAL` |
| `sync <source>` | Runs one sync, then exits (non-zero on failure) |
| `sources` | Lists registered sources |
| `healthcheck` | Exits 0 if the local `/healthz` is UP; used by the container healthcheck |

From the repo root, `task ingest -- <source>` runs `sync` inside the running Compose stack. `noop` is a test source that does nothing.

Every run writes a row to `ingestion_runs` (source, start/finish, status, inserted/updated/unchanged/skipped counts, error).

## Configuration

Environment only; see [.env.example](../../.env.example).

| Variable | Default | |
| --- | --- | --- |
| `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | `localhost`, `5432`, `audionekt`, `audionekt`, empty | Postgres connection |
| `DB_SSLMODE` | libpq default | e.g. `disable` for the local stack |
| `INGEST_HTTP_PORT` | `8090` | `/healthz` port |
| `INGEST_SOURCES` | empty | Comma-separated sources `serve` schedules |
| `INGEST_INTERVAL` | `24h` | Go duration between scheduled runs |
| `INGEST_LOG_LEVEL` | `info` | `debug`, `info`, `warn`, `error`; logs are JSON (`log/slog`) |

## Adding a source

Add one file under `internal/source` that implements `source.Source` and calls `source.Register` from `init()`, plus its tests. `Sync` must be idempotent (upsert by source ID). The core API owns the schema: new tables go in a core-api migration ticket.

## Tests

```sh
go test -race ./...
```

Tests that need Postgres use `internal/testdb` from `TestMain`: it builds `infra/postgres` with Testcontainers, then runs the `flyway/flyway` image, at the version core-api pins in `build.gradle.kts`, against `services/core-api/src/main/resources/db/migration`. Tests never call live upstream APIs; sources test against committed fixtures.
