# Test fixtures

Recorded responses the source tests replay through `httptest` (or read from disk). No test calls a live API.

- `ticketmaster/events_page.json`: one Discovery API v2 `/events.json` page in the real response shape. The events, IDs and URLs are illustrative.
- `osm/overpass.json`: an Overpass `out center tags` response.
  - The named Chicago shops and studios are real OpenStreetMap elements (© OpenStreetMap contributors, ODbL-1.0), recorded 2026-12-07.
  - Elements 1005, 1006, 1008 and relation 3007 are synthetic. They cover a radio studio, an unnamed shop, a practice studio and a relation center.
