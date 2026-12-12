# core-api

**Language:** Kotlin + Spring Boot · **Starts:** Phase 0

The modular-monolith core of Audionekt. Owns the domain (users, social, places, events, listings), the Postgres schema and its Flyway migrations, auth sessions, feature-flag evaluation, and location-privacy enforcement.

Modules talk to each other only through public module interfaces. See [ADR-0001](../../docs/adr/0001-architecture.md), [ADR-0002](../../docs/adr/0002-backend-languages.md) and [ADR-0003](../../docs/adr/0003-data-store-and-model.md).

## HTTP API

Read-only, JSON with snake_case fields. Errors are `application/problem+json`; a 400 names the bad query parameter in `parameter`. springdoc serves the OpenAPI spec at `/v3/api-docs`, which you can import into Postman (Import → Link → `http://localhost:8080/v3/api-docs`). The same spec is committed as `packages/contracts/openapi/core-api.json`; `OpenApiContractTest` fails when they differ, and `./gradlew updateOpenApi` regenerates it.

| Endpoint | Notes |
| --- | --- |
| `GET /places` | Filters: `category` (repeatable: `recording_studio`, `rehearsal_space`, `record_store`, `instrument_store`) and at most one area (below). Sorted by distance with `near`, each item then carrying `distance_m`; otherwise by name. |
| `GET /places/{id}` | Includes `sources`, each with `license` and `attribution` |
| `GET /metros/nearest?lat=&lng=` | Closest metro by center within 150 km, else 404 |
| `GET /metros/{slug}/neighborhoods` | Names and slugs; `?geometry=true` adds simplified GeoJSON (about 11 m tolerance) |
| `GET /venues` | Area filters plus `has_upcoming_shows` (`true`: has a not-cancelled show from now on; `false`: has none). Sorted like `/places`. |
| `GET /venues/{id}` | A venue |
| `GET /venues/{id}/shows` | `from`/`to` and `status`, as for `/shows` |
| `GET /shows` | Area filters (on the venue's location), `from`/`to`, `genre` (repeatable, case-insensitive), `status` (repeatable). Sorted by `starts_at`, or by venue distance with `near`. Each show embeds `venue {id, name, location}`. |
| `GET /shows/{id}` | A show, whatever its status |

Batch lookups, for the BFF's DataLoaders:
- `GET /places?ids=`, `GET /venues?ids=` and `GET /shows?ids=` take up to 200 comma-separated (or repeated) UUIDs. They return those rows in the order asked for, on one page, skipping unknown ids; shows come back whatever their date or status. `ids` can't be combined with any other parameter (400 naming `ids`).
- `GET /shows?venue_ids=` (up to 200) limits a normal show list to those venues, with the usual window, status, genre, area and paging parameters. Each show's `venue.id` says which venue it belongs to.

Show windows:
- `from` and `to` are inclusive. Each is an ISO-8601 date-time with offset (`2027-01-15T02:00:00Z`) or a date (`2027-01-15`).
- A date matches the show's local date, so `to=2027-01-14` includes a 23:30 show in Chicago that starts on the 15th in UTC.
- Defaults are now through now + 90 days.
- A show with a TBA time (stored at local midnight) matches an instant `from`, including the default, until the end of its local date. `has_upcoming_shows` uses the same rule.
- `status` defaults to everything except `cancelled`.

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
curl 'localhost:8080/shows?near=41.8781,-87.6298&radius_m=5000'
```

## Sign-in

Discord and Twitch through Spring Security's OAuth2 client ([ADR-0006](../../docs/adr/0006-identity.md)). The browser only talks to the BFF, which proxies `/auth/*` here.

- `GET /auth/login/{discord|twitch}` redirects to the provider. Started while signed in, it links that provider to the current user instead.
- The provider returns to `{PUBLIC_BASE_URL}/auth/callback/{provider}`, which signs in (creating the user on first login, with a de-duplicated handle from the provider username) and redirects to `AUTH_SUCCESS_REDIRECT`. Failures add `auth_error`: `identity_in_use` (that account already belongs to another user; nothing is merged), `access_denied` (cancelled at the provider) or `login_failed`.
- Later logins match on `(provider, provider_user_id)` and refresh the provider username and avatar.
- Scopes: Discord `identify connections`; Twitch none. Verified Discord connections (type, name, visibility) go in `user_connections`; nothing exposes them yet. Provider tokens are used once to read the profile and not stored.
- A provider with no client id or secret is disabled: `/auth/login/{provider}` returns 404.

Setting up the apps (owner check):
1. Discord: create an application at <https://discord.com/developers/applications>; under OAuth2 add the redirect `http://localhost:4000/auth/callback/discord` and copy the client id and secret into `.env` as `DISCORD_CLIENT_ID` / `DISCORD_CLIENT_SECRET`.
2. Twitch: register an application at <https://dev.twitch.tv/console/apps> with the redirect `http://localhost:4000/auth/callback/twitch`, and set `TWITCH_CLIENT_ID` / `TWITCH_CLIENT_SECRET`.
3. `task up`, open `http://localhost:4000/auth/login/discord` (once the BFF proxies `/auth/*`), then `GET /me` with the session cookie.

## Friends and blocks

Session-protected (`social` module). One `friendships` row per pair of users, `requested` then `accepted`.

| Endpoint | Notes |
| --- | --- |
| `POST /friends/requests {"user_id"}` | 201 with the request. If they already asked you, accepts theirs: 200 with the friendship. 409 if already friends, already asked, or you blocked them. |
| `POST /friends/requests/{id}/accept` / `decline` | Addressee only |
| `DELETE /friends/requests/{id}` | Requester cancels |
| `DELETE /friends/{user_id}` | Unfriend |
| `GET /friends` | Most recently accepted first |
| `GET /friends/requests?direction=incoming\|outgoing` | Pending, newest first; default `incoming` |
| `POST /blocks {"user_id"}` / `DELETE /blocks/{user_id}` / `GET /blocks` | Idempotent block and unblock |

- Lists page with `limit`/`cursor` like the rest of the API.
- Targeting yourself is a 400 naming `field: user_id`.
- Blocking deletes any friendship or pending request between the two, either way, and stops new ones. To the blocked user the blocker doesn't exist: their profile, handle lookup and batch entry 404 or drop out, and requests to them 404. The blocker still sees the blocked user.
- `social.api.SocialApi` exposes `areFriends(a, b)` and `isBlocked(a, b)` (either direction); `FriendRequested` and `FriendAccepted` are published as Spring application events.

```sh
curl -X POST localhost:8080/friends/requests -H 'X-Audionekt-Client: bff' -H 'Content-Type: application/json' \
  -b "AUDIONEKT_SESSION=$ANN" -d "{\"user_id\":\"$BOB_ID\"}"
curl localhost:8080/friends/requests -b "AUDIONEKT_SESSION=$BOB"
```

## User-created shows

Behind the `diy-shows` flag ([ADR-0008](../../docs/adr/0008-location-privacy-and-legal.md)); every endpoint here is a 404 when it's off for the caller. They live in `shows` with `source = 'user'` and a host.

| Endpoint | Notes |
| --- | --- |
| `GET /shows/waiver` | `{version, url}` of the waiver for private-location shows ([docs/legal/diy-show-waiver-v1.md](../../docs/legal/diy-show-waiver-v1.md), a placeholder until the owner replaces it) |
| `POST /shows` | 201. Exactly one of `venue_id` (public venue location) or `location` (private; needs the current `waiver_version`). |
| `PATCH /shows/{id}` | Host only. Absent fields are unchanged; `description`, `ends_at`, `genre`, `ticket_url` clear with null. |
| `POST /shows/{id}/cancel` | Host only; idempotent. A cancelled show can't be edited (409). |

- Validation: `name` 1–120, `description` ≤ 2000, `starts_at` in the future, `ends_at` after it, the point (or venue) inside a known metro, `visibility` `public|friends`, `reveal_exact_to` `nobody|friends|everyone`, `https` `ticket_url`.
- A private location is stored as `location_exact` plus `location_public`, a random point 200–400 m away. It's regenerated only when the exact point moves more than 50 m (or drifts out of that band), so repeated edits can't be averaged. Tune with `audionekt.diy-shows.*`.
- These responses (and `GET /me/shows`, what I host, cancelled included, latest first) are the host's view, with both points. Nobody else gets them.
- Public reads (`/shows`, `/shows/{id}`, `/shows?ids=`, `/venues/{id}/shows`) include user shows only when `diy-shows` is on for the viewer and they may see the show: `public` ones, or `friends` ones of a friend, never across a block either way.
- Every show has `location` and `location_precision`. The point is the venue's (`exact`), or for a private location the exact point only for the host or when `reveal_exact_to` allows (`friends`, `everyone`); everyone else gets the public point (`approximate`). Area filters and distance sorting use that same point, so a filter can't find the exact spot.
- Venue lists (`has_upcoming_shows`) and the `venues` tiles never count user shows.

```sh
curl -X POST localhost:8080/shows -H 'X-Audionekt-Client: bff' -H 'Content-Type: application/json' -b "AUDIONEKT_SESSION=$HOST" \
  -d '{"name":"Basement show","starts_at":"2027-01-15T02:00:00Z","location":{"lat":41.9231,"lng":-87.7093},"waiver_version":"v1"}'
```

## Saved items

A signed-in user's watchlist of shows, venues and places (`saved_items`, owned by `social`).

| Endpoint | Notes |
| --- | --- |
| `PUT /me/saved/{type}/{id}` | 204, idempotent. `type` is `show`, `venue` or `place`; 404 unless the item exists and you may see it (the same rules as `GET /shows/{id}`). |
| `DELETE /me/saved/{type}/{id}` | 204, idempotent. |
| `GET /me/saved?type=&limit=&cursor=` | Newest first, `{type, id, saved_at}` only; the BFF fills in details. |

Visibility is re-checked on every read: a saved show you can no longer see (unfriended, blocked, `diy-shows` off) or an item that no longer exists is left out but stays saved, so a page can hold fewer than `limit` items. Follow `next_cursor` until it's null.

## Place submissions and claims

Users grow the places layer ([ADR-0007](../../docs/adr/0007-data-ingestion.md)); admins (`ADMIN_IDENTITIES`) moderate.

| Endpoint | Who | Notes |
| --- | --- | --- |
| `POST /places/submissions` | signed in | 201 `pending`. `commercial_or_public` must be `true`: no homes. A likely duplicate (same metro and category, within 75 m, `pg_trgm` similarity ≥ 0.6, the ingestion matcher's rules; `audionekt.places.match.*`) is a 409 with `existing_place_id`. |
| `POST /places/{id}/claims` | signed in | 201 `pending`, with `evidence`. One pending claim per user per place; managers can't claim again (409). |
| `GET /places/submissions/pending`, `GET /places/claims/pending` | admin | Oldest first. |
| `POST /places/submissions/{id}/approve` | admin | Creates the place with a `place_sources` row `source = 'user'`; 409 if a place now duplicates it. |
| `POST /places/claims/{id}/approve` | admin | Adds the claimant to `place_managers` and sets `claimed_at`. |
| `POST /places/{submissions,claims}/{id}/reject` | admin | `note` required. Only `pending` ones can be reviewed (409). |
| `PATCH /places/{id}` | managers, admins | Managers: `description`, `website`, `phone`, `address_line1`, `address_line2` (null clears). `name`, `category`, `location`: admins only (403). |
| `GET /me/submissions`, `GET /me/claims` | signed in | Mine, newest first, with `status` and the `review_note`. |

## Events

Domain events go to RabbitMQ's `audionekt.events` topic exchange, wrapped in the envelope from `packages/contracts/events` with the routing key equal to the event type (ADR-0005). Today that's `notification.created`, sent for every new notification.

- Spring Modulith's event publication registry is the transactional outbox: publishing an event writes an `event_publication` row (V15) in the same transaction, and the event is sent only after it commits. A rolled-back transaction sends nothing.
- If the broker is down, the row stays incomplete and is resent on startup and every `EVENTS_RESUBMIT_INTERVAL` (default `PT1M`). Resends keep the same envelope `id`, so consumers drop duplicates.
- Sent rows are deleted after `EVENTS_RETENTION` (default `P7D`).
- Broker settings come from `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME` and `RABBITMQ_PASSWORD`; Compose passes its own broker's.
- `NotificationEvents` maps each event to its envelope; the root package's `Events.kt` holds the envelope, exchange and outbox jobs. Tests validate sent messages against the JSON Schemas (`EventsOutboxIntegrationTest`, `EventsBrokerDownIntegrationTest`).

### Consumed: show changes

The core API consumes ingestion's `show.updated` and `show.cancelled` (`ShowChanges` in `notifications`) and notifies the users who saved the show.

- It declares its own durable queue, `core-api.show-changes`, bound to both types, and the dead-letter queue `core-api.show-changes.dlq`.
- A cancellation creates `show_cancelled`; a start time change creates `show_rescheduled`. A status-only change (e.g. to postponed) creates nothing. Only savers who may still see the show are notified (ADR-0008). The summary is the show's id and name, never a location.
- Idempotent: the event id goes into `processed_events` (consumer `core-api.show-changes`) in the same transaction as the notifications, so a redelivered event creates nothing.
- A message that fails, whether from a schema mismatch or anything else, is retried `NOTIFICATIONS_SHOW_CHANGE_RETRIES` times (default `3`). Backoff starts at `NOTIFICATIONS_SHOW_CHANGE_RETRY_BACKOFF` (default `PT1S`) and doubles. The message is then logged with its event id and dead-lettered, so it never blocks the queue.
- Messages are checked against `packages/contracts/events/show.*.v1.json` in code. `ShowChangesTest` checks that the code accepts exactly what the schemas accept; `ShowChangesIntegrationTest` covers the queue end to end.

## Feature flags

Flags are evaluated only here (ADR-0008), with LaunchDarkly's server-side Java SDK, through the `FeatureFlags` component in the root package `com.audionekt.core` (outside the five modules, so any module can use it). Every flag is a `Flag` entry with its LaunchDarkly key and is off by default. `GET /me` returns them as `features`, e.g. `"features": { "diy-shows": false }`.

- `LAUNCHDARKLY_SDK_KEY` empty (the default): the SDK runs offline and every flag is off.
- With a key, the SDK streams flags in the background. Startup never waits for LaunchDarkly; until it connects, flags are off.
- A flag is evaluated for a `user` context keyed by the user's id, with an `is_admin` attribute, or for an anonymous context. Nothing else about the user is sent.
- Tests feed flags from LaunchDarkly's `TestData` source (see `FeatureFlagsIntegrationTest`); nothing calls LaunchDarkly.

Setting it up (free Developer plan):
1. Sign up at [launchdarkly.com](https://launchdarkly.com), create a project (e.g. `audionekt`), and keep its default `Production` and `Test` environments.
2. In the project, create a **boolean** flag with key `diy-shows`. Leave "SDKs using Client-side ID" off: only the server SDK evaluates it. Set the default (off) variation to `false`.
3. Target only yourself: in the flag's environment, turn targeting **on**, add an individual target for context kind `user` with your user id from `GET /me` (`id`) serving `true`, and leave the default rule serving `false`. Alternatively, add a rule "`is_admin` is `true`" serving `true` to cover every admin from `ADMIN_IDENTITIES`.
4. Copy the environment's **SDK key** (Project settings → Environments → SDK key, starts with `sdk-`) into `.env` as `LAUNCHDARKLY_SDK_KEY` and restart the core API (`task up`).
5. `GET /me` now shows `"diy-shows": true` for you and `false` for everyone else.
