# core-api

**Language:** Kotlin + Spring Boot · **Starts:** Phase 0

The modular-monolith core of Audionekt. Owns the domain (users, social, places, events, listings), the Postgres schema and its Flyway migrations, auth sessions, feature-flag evaluation, and location-privacy enforcement.

Modules talk to each other only through public module interfaces. See [ADR-0001](../../docs/adr/0001-architecture.md), [ADR-0002](../../docs/adr/0002-backend-languages.md) and [ADR-0003](../../docs/adr/0003-data-store-and-model.md).

## HTTP API

Read-only, JSON with snake_case fields. Errors are `application/problem+json`; a 400 names the bad query parameter in `parameter`. springdoc serves the OpenAPI spec at `/v3/api-docs`, which you can import into Postman (Import → Link → `http://localhost:8080/v3/api-docs`).

| Endpoint | Notes |
| --- | --- |
| `GET /places` | Filters: `category` (repeatable: `recording_studio`, `rehearsal_space`, `record_store`, `instrument_store`) and at most one area (below). Sorted by distance with `near`, each item then carrying `distance_m`; otherwise by name. |
| `GET /places/{id}` | Includes `sources`, each with `license` and `attribution` |
| `GET /metros/nearest?lat=&lng=` | Closest metro by center within 150 km, else 404 |
| `GET /metros/{slug}/neighborhoods` | Names and slugs; `?geometry=true` adds simplified GeoJSON (about 11 m tolerance) |

Shared list conventions (the events endpoints use the same ones):
- Points are `{ "lat", "lng" }`.
- One area filter:
  - `near=lat,lng` plus `radius_m` (1 to 50,000, required with `near`);
  - `bbox=minLng,minLat,maxLng,maxLat` (edges inclusive);
  - `neighborhood=<slug>` (plus `metro=<slug>` if the slug is ambiguous).
- Paging: `limit` (default 50, max 200) and `cursor`, the opaque `next_cursor` of the previous page; `next_cursor` is `null` on the last page.
- The parsing lives in `places.api` (`AreaParams`, `Area`, `Cursor`, `Limit`), so other modules reuse it without crossing module boundaries.

```sh
curl 'localhost:8080/places?category=record_store&neighborhood=logan-square'
```
