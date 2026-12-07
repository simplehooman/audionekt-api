# ADR-0003: Data store and model

**Status:** accepted · 2026-12-06

## Decision

PostgreSQL with PostGIS is the single source of truth; geo queries (nearby, within a neighborhood, distance sort) run in the database.

**Why:** relational data (friendships, venue to show, user to listing) plus first-class spatial indexes in one store. Mongo and CouchDB were considered and dropped: nothing in v1 needs a document store.

## Model

| Entity | Purpose | Geo | Phase |
| --- | --- | --- | --- |
| User | Person, band or solo artist; profile, genres, links | Home metro only | v1 |
| Friendship | Bidirectional: requested, accepted | | v1 |
| Venue | Tracked entity for shows | Exact point | v1 |
| Show | Belongs to a venue; source = Ticketmaster or user-created | Via venue; DIY fuzzed | v1 |
| Place | Studio, record store, music shop on the map | Exact point | v1 |
| SavedItem | User's watchlist of shows, places, listings | | v1 |
| Notification | Event reminders, friend requests, messages, price drops | | Later |
| Credit | Links users to work; verified when the other party confirms it, with MusicBrainz/Discogs matching as a later extra badge | | Later |
| GearListing | Item for sale | Fuzzed until disclosed | Later |
| Message / Thread | Chat between friends | | Later |

## Conventions

- Schema migrations are owned by the core API (Flyway).
- The core API reads and writes with plain SQL through Spring's `JdbcClient`; no JPA/Hibernate entities (recorded 2026-12-07). Spatial queries stay in SQL where PostGIS functions are visible and tunable. See [database conventions](../conventions/database.md#data-access).
- UUID primary keys.
- Every geo column is `geography(Point, 4326)` with a GiST index.
- Fuzzed locations store both the exact point (private) and a public jittered point.
