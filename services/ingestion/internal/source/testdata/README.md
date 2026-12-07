# Test fixtures

Recorded responses the source tests replay through `httptest` (or read from disk). No test calls a live API.

- `ticketmaster/events_page.json`: one Discovery API v2 `/events.json` page in the real response shape. The events, IDs and URLs are illustrative.
- `osm/overpass.json`: an Overpass `out center tags` response.
  - The named Chicago shops and studios are real OpenStreetMap elements (© OpenStreetMap contributors, ODbL-1.0), recorded 2026-12-07.
  - Elements 1005, 1006, 1008 and relation 3007 are synthetic. They cover a radio studio, an unnamed shop, a practice studio and a relation center.
- `overture/places.parquet`: 15 real Chicago rows from Overture release 2026-11-18.0 (© Overture Maps Foundation; CDLA-Permissive-2.0 / Apache-2.0 per row's `sources`).
  - It keeps only the columns the source reads, and `names` is reduced to `primary`.
  - It covers mapped and unmapped categories, a low-confidence row, a closed place, and five places that are also in the OSM fixture.
- `neighborhoods/community_areas.geojson`: 4 of the 77 City of Chicago community areas (Logan Square, Lower West Side, McKinley Park, O'Hare, a 3-part MultiPolygon). The features are unmodified from the data portal export.
