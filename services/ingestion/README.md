# ingestion

**Language:** Go · **Starts:** Phase 1

Scheduled worker that seeds and syncs map data for the Chicago metro: venues and shows from Ticketmaster, places (studios, record stores, music shops) from OpenStreetMap and Overture Maps. Upserts by source ID so reruns are safe.

In Phase 1 ingestion writes to Postgres only. Emitting `show.created` / `show.updated` to RabbitMQ starts in Phase 4, when the realtime service exists to consume them ([ADR-0007](../../docs/adr/0007-data-ingestion.md#event-emission-timing-recorded-2026-12-07)).

See [ADR-0007](../../docs/adr/0007-data-ingestion.md).

## Commands

One binary, `ingestion`:

| Command | What it does |
| --- | --- |
| `serve` | Serves `/healthz` (checks Postgres) on `INGEST_HTTP_PORT`. If the database has no venues, first seeds it by running neighborhoods, ticketmaster, osm and overture once, in that order (`/healthz` is 503 `SEEDING` meanwhile). Then runs each of `INGEST_SOURCES` one interval after its last successful run. Relays [outbox events](#events) every `INGEST_OUTBOX_RELAY_INTERVAL` |
| `sync <source>` | Runs one sync, relays the outbox, then exits (non-zero if the sync failed; a broker outage only logs a warning) |
| `seed` | The seed `serve` runs: if the database has no venues, runs neighborhoods, ticketmaster, osm and overture once, in that order; otherwise does nothing. Then relays the outbox and exits, non-zero if a source failed. For a Kubernetes Job, where nothing runs `serve` |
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
| `INGEST_MODE` | `fixtures` | `fixtures` or `live` (see below) |
| `INGEST_FIXTURES_DIR` | `/fixtures` (in the image) | Fixture files; `services/ingestion/fixtures` in the repo |
| `INGEST_SOURCES` | empty in fixtures mode; `neighborhoods,ticketmaster,osm,overture` in live mode | Comma-separated sources `serve` schedules |
| `INGEST_INTERVAL_<SOURCE>` | ticketmaster `6h`, osm and overture `168h`, neighborhoods `720h`, others `24h` | Go duration between scheduled runs of a source |
| `INGEST_LOG_LEVEL` | `info` | `debug`, `info`, `warn`, `error`; logs are JSON (`log/slog`) |
| `INGEST_METRO` | `chicago` | `metros.slug` the sources sync |
| `TICKETMASTER_API_KEY` | empty | Discovery API key; with none, `ticketmaster` is recorded as skipped |
| `INGEST_TM_HORIZON_DAYS` | `180` | Days ahead (from today in the metro's timezone) |
| `INGEST_TM_CALL_BUDGET` | `1000` | Most Discovery calls per run, retries included |
| `INGEST_MATCH_RADIUS_M` | `75` | Place matching: max distance to an existing place |
| `INGEST_MATCH_MIN_SIMILARITY` | `0.6` | Place matching: min `pg_trgm` name similarity |
| `INGEST_OSM_OVERPASS_URL` | `https://overpass-api.de/api/interpreter` | Overpass endpoint |
| `INGEST_OVERTURE_RELEASE` | `2026-11-18.0` | Pinned Overture Maps release |
| `INGEST_OVERTURE_BASE_URL` | `s3://overturemaps-us-west-2/release` | Where releases live (`s3://` or a local directory) |
| `INGEST_OVERTURE_MIN_CONFIDENCE` | `0.5` | Skip places below this confidence |
| `INGEST_NEIGHBORHOODS_URL` | Chicago community areas | GeoJSON FeatureCollection of neighborhood boundaries |
| `INGEST_NEIGHBORHOODS_EXPECTED` | `77` for the Chicago default | Required feature count (0 = no check) |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` | `localhost`, `5672`, `audionekt`, empty | Broker the outbox relay publishes to |
| `INGEST_OUTBOX_RELAY_INTERVAL` | `5s` | Time between `serve`'s relay runs |
| `INGEST_OUTBOX_RETENTION` | `168h` | Published outbox rows older than this are deleted (hourly by `serve`, and at the end of every `sync` and `seed`) |

## Fixtures vs live

`INGEST_MODE=fixtures`, the default in `.env.example`, needs no API keys and no network:
- every source reads the committed files in [`fixtures/`](fixtures), which are baked into the image at `/fixtures`;
- HTTP sources go through an in-process transport that never leaves the process;
- Overture reads a local Parquet file.

A fresh `task up` seeds the database from them before ingestion reports healthy.

| Fixture | Contents |
| --- | --- |
| `ticketmaster/events.json` | 78 illustrative Discovery API events at 26 real Chicago venues, with invented artists. Dates are relative to `_fixture.anchorDate` and are moved forward to today when served, so shows never go stale. Includes cancelled, postponed, rescheduled and time-TBA shows. |
| `osm/overpass.json` | 41 Overpass elements: 23 music places and 18 Chicago music venues (© OpenStreetMap contributors, ODbL) |
| `overture/places.parquet` | 43 rows from Overture release 2026-11-18.0: 25 music places and 18 Chicago music venues (CDLA-Permissive-2.0 / Apache-2.0 per row) |
| `neighborhoods/community_areas.geojson` | All 77 City of Chicago community areas, unmodified |

The seed makes 32 places across all four categories; 14 of them come from both OSM and Overture.

`INGEST_MODE=live` calls the real sources on the schedules above:
- Ticketmaster needs `TICKETMASTER_API_KEY` in `.env` (free key from https://developer.ticketmaster.com). Without one, its runs are recorded as `skipped`.
- `task ingest:live` runs every live source once against the running stack, whatever the stack's mode.
- A run of a source never overlaps another run of the same source, even across processes; this is enforced with a Postgres advisory lock, and the losing run is recorded as `skipped`.

## Sources

### `ticketmaster`

Music events (`classificationName=Music`) from the Discovery API v2, upserted into `venues` and `shows` by Ticketmaster ID, in one transaction per page.

- **Area:** the metro's center plus a radius reaching the farthest corner of `metros.bounds`, so the circle covers the whole metro. Venues outside the bounds are skipped. The Chicago DMA was not used because it also pulls in markets outside the metro (north-west Indiana, south-east Wisconsin), and `metros` is what the rest of the app uses.
- **Quota:** 5 requests/second client-side, retries with backoff on 429/5xx (honouring `Retry-After`), and `INGEST_TM_CALL_BUDGET` calls per run.
- **Paging:** Discovery returns at most 1,000 results per query (`size * page < 1000`). The window is fetched in 7-day slices; a slice reporting more than 1,000 events is halved until it fits.
- **Mapping:** `starts_at` is UTC; `local_date` and `timezone` are as Ticketmaster reports them. When the time is TBA, `starts_at` is local midnight and `time_tba` is true. Status `cancelled`/`canceled`, `postponed` and `rescheduled` map directly; anything else (`onsale`, `offsale`) is `scheduled`. One image is kept (the widest 16:9) plus the ticket URL.
- **Never deletes:** shows that vanish upstream stay as they are; `last_synced_at` shows staleness. Events whose venue has no coordinates, no date, or a location outside the metro are skipped and counted.

### Place matching

`source.UpsertPlace` is shared by every place source (`osm`, `overture`). Each source record becomes one `place_sources` row:

1. A record already in `place_sources` keeps its place, so re-runs re-link to the same place.
2. A new record links to the existing place in the same metro and category, within `INGEST_MATCH_RADIUS_M`, with `similarity(name)` ≥ `INGEST_MATCH_MIN_SIMILARITY`. The highest similarity wins, then the nearest.
3. Otherwise it creates a place.

When a record is its place's only source, the place follows it (name, address, location). Otherwise a record only fills place columns that are still empty.

Users own some places (core API place submissions and claims), and syncs never overwrite them:

- A place created from a user submission (a `place_sources` row with `source = 'user'`) is never modified. OSM and Overture records can still link to it as extra sources.
- A claimed place (`claimed_at` set) keeps the fields its managers edit: `website`, `phone`, `address_line1`, `address_line2` (and `description`, which syncs never touch). Its other columns and its own `place_sources` rows follow the rules above.

### `osm`

One Overpass query per run, bounded by `metros.bounds`, with `out center tags` so ways and relations use their center point. The tag table is `source.OSMTags`:

| OSM tags | Category |
| --- | --- |
| `shop=music` | `record_store` |
| `shop=musical_instrument` | `instrument_store` |
| `amenity=studio` + `studio=audio` / `music` / `recording` | `recording_studio` |
| `amenity=rehearsal_studio`, or `amenity=studio` + `studio=musical_instrument_practice` / `rehearsal` | `rehearsal_space` |
| `amenity=music_venue`, `amenity=concert_hall`, or `amenity=nightclub`/`bar`/`pub` + `live_music=yes` / `music=live` | venue (`venues` + `venue_sources`) |

Elements without a name are skipped. Records carry `license = 'ODbL-1.0'` and `attribution = '© OpenStreetMap contributors'`. The client sends a descriptive User-Agent and backs off on 429/5xx (including 504), with at most 4 attempts.

### `overture`

Reads the places theme of the pinned release (`2026-11-18.0`, the latest when P1-6 landed) straight from Overture's public GeoParquet with DuckDB (`github.com/duckdb/duckdb-go/v2`).

- **Filtering:** the query filters on the `bbox` column, so DuckDB skips row groups outside the metro using their statistics and nothing is downloaded in full. A Chicago run reads about 0.5 M rows' worth of row groups.
- **Categories:** mapped from `taxonomy.hierarchy` (the old `categories` field is gone) through `source.OvertureTaxonomy`; the most specific mapped entry wins.

| Overture category | Category |
| --- | --- |
| `vinyl_record_store`, `music_and_dvd_store` | `record_store` |
| `musical_instrument_and_pro_audio_store`, `musical_instrument_store`, `guitar_store`, `piano_store`, `dj_equipment_store` | `instrument_store` |
| `recording_and_rehearsal_studio`, `music_production`, `music_production_service` | `recording_studio`, or `rehearsal_space` when the name says "rehearsal" |
| `music_venue`, `concert_hall`, `jazz_and_blues`, `live_music_venue`, `amphitheater`, `opera_house` | venue (`venues` + `venue_sources`) |

- **Skips:** places with `confidence` below `INGEST_OVERTURE_MIN_CONFIDENCE` and `operating_status = 'permanently_closed'` are skipped.
- **Location:** the bbox center, which for a point is the point to well under a meter. This avoids DuckDB's spatial extension.
- **Licensing:** per record from the record-level `sources` entries: `license` (CDLA-Permissive-2.0 for most datasets, Apache-2.0 for Foursquare), and `attribution` = `© Overture Maps Foundation (<datasets>)`.
- **Runtime:** DuckDB needs cgo, so the image uses `distroless/cc`. For `s3://` paths, DuckDB downloads its `httpfs` extension at run time into a temp dir.

### `neighborhoods`

Loads the City of Chicago [Boundaries - Community Areas](https://data.cityofchicago.org/d/igwz-8jzy) dataset (GeoJSON) into `neighborhoods`.

- **Count check:** a run that does not get exactly 77 features fails before writing anything.
- **Names and slugs:** names come from `community` in title case, with `O'Hare` and `McKinley Park` special-cased. Slugs follow, e.g. `logan-square`, `ohare`. These are official community areas, so informal neighborhoods such as Pilsen fall inside one (Lower West Side).
- **Geometry:** must be a Polygon or MultiPolygon. Invalid geometry is repaired with `ST_MakeValid` (logged), and everything is stored as a MultiPolygon in SRID 4326.
- **Upsert:** by `(metro_id, slug)` in one transaction. A row is updated only when its name or boundary changed (`ST_Equals`), so reruns are no-ops.

## Events

Ticketmaster writes a `show.created`, `show.updated` or `show.cancelled` event ([schemas](../../packages/contracts/events)) to `ingestion_outbox` in the same transaction as the show upsert (ADR-0005):

| Upsert | Event |
| --- | --- |
| New show | `show.created` |
| Status became `cancelled` | `show.cancelled` (`changes.status`, plus `changes.starts_at` if it also moved) |
| Status or start time otherwise changed | `show.updated` with the changed fields |
| Anything else (name, image, performers, or nothing) | none |

Events carry IDs, the source, status and start times, never a location. The relay (`internal/outbox`) publishes unpublished rows in `(created_at, id)` order to the `audionekt.events` topic exchange, routing key = event type, as persistent JSON messages with `message_id` = event ID. It waits for each publisher confirm, marks the rows published, and stops at the first failure, so rows stay in the outbox while RabbitMQ is down and go out, still in order, on the next run. Delivery is at least once; consumers deduplicate on the event ID. An advisory lock keeps `serve`'s relay and a `sync`'s from running at once.

## Adding a source

Add one file under `internal/source` that implements `source.Source` and calls `source.Register` from `init()`, plus its tests. `Sync` must be idempotent (upsert by source ID). The core API owns the schema: new tables go in a core-api migration ticket.

## Tests

```sh
go test -race ./...
```

Tests that need Postgres use `internal/testdb` from `TestMain`: it builds `infra/postgres` with Testcontainers, then runs the `flyway/flyway` image, at the version core-api pins in `build.gradle.kts`, against `services/core-api/src/main/resources/db/migration`. Tests never call live upstream APIs; sources test against committed fixtures. Outbox tests also start RabbitMQ (`internal/testmq`, the image `docker-compose.yml` runs) and validate every event against `packages/contracts/events` (`internal/eventschema`).
