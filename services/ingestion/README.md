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
| `INGEST_METRO` | `chicago` | `metros.slug` the sources sync |
| `TICKETMASTER_API_KEY` | empty | Discovery API key; with none, `ticketmaster` is recorded as skipped |
| `INGEST_TM_HORIZON_DAYS` | `180` | Days ahead (from today in the metro's timezone) |
| `INGEST_TM_CALL_BUDGET` | `1000` | Most Discovery calls per run, retries included |

## Sources

### `ticketmaster`

Music events (`classificationName=Music`) from the Discovery API v2, upserted into `venues` and `shows` by Ticketmaster ID, in one transaction per page.

- **Area:** the metro's center plus a radius reaching the farthest corner of `metros.bounds`, so the circle covers the whole metro. Venues outside the bounds are skipped. The Chicago DMA was not used because it also pulls in markets outside the metro (north-west Indiana, south-east Wisconsin), and `metros` is what the rest of the app uses.
- **Quota:** 5 requests/second client-side, retries with backoff on 429/5xx (honouring `Retry-After`), and `INGEST_TM_CALL_BUDGET` calls per run.
- **Paging:** Discovery returns at most 1,000 results per query (`size * page < 1000`). The window is fetched in 7-day slices; a slice reporting more than 1,000 events is halved until it fits.
- **Mapping:** `starts_at` is UTC; `local_date` and `timezone` are as Ticketmaster reports them. When the time is TBA, `starts_at` is local midnight and `time_tba` is true. Status `cancelled`/`canceled`, `postponed` and `rescheduled` map directly; anything else (`onsale`, `offsale`) is `scheduled`. One image is kept (the widest 16:9) plus the ticket URL.
- **Never deletes:** shows that vanish upstream stay as they are; `last_synced_at` shows staleness. Events whose venue has no coordinates, no date, or a location outside the metro are skipped and counted.

## Adding a source

Add one file under `internal/source` that implements `source.Source` and calls `source.Register` from `init()`, plus its tests. `Sync` must be idempotent (upsert by source ID). The core API owns the schema: new tables go in a core-api migration ticket.

## Tests

```sh
go test -race ./...
```

Tests that need Postgres use `internal/testdb` from `TestMain`: it builds `infra/postgres` with Testcontainers, then runs the `flyway/flyway` image, at the version core-api pins in `build.gradle.kts`, against `services/core-api/src/main/resources/db/migration`. Tests never call live upstream APIs; sources test against committed fixtures.
