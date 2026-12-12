# bff

**Language:** TypeScript (Node 26, ESM, strict) · **Framework:** Apollo Server 5 on Express 5 · **Starts:** Phase 2

The GraphQL backend-for-frontend ([ADR-0001](../../docs/adr/0001-architecture.md)). It implements the contract in [`packages/contracts/graphql/schema.graphql`](../../packages/contracts/graphql/schema.graphql) and answers every query by calling the core API over REST. It owns no data.

| Path | |
| --- | --- |
| `GET /graphql` | Apollo Sandbox (outside production) |
| `POST /graphql` | GraphQL |
| `GET /healthz` | `200 {"status":"ok"}` when the core API's `/actuator/health` is up, otherwise `503` |
| `/auth/*` | Reverse proxy to the core API's sign-in routes (see [Sessions](#sessions)) |

## Commands

From the repo root, `pnpm install` once (one workspace and lockfile for all TypeScript packages). Then from `apps/bff`:

```sh
pnpm dev     # watch mode; needs CORE_API_URL, MARTIN_PUBLIC_URL and REALTIME_PUBLIC_URL (see below)
pnpm lint    # ESLint and tsc --noEmit
pnpm test    # Vitest
pnpm gen     # regenerate src/generated (also `task gen` from the root)
pnpm build   # compile to dist/
```

Running it against the local stack outside Compose:
`CORE_API_URL=http://localhost:8080 MARTIN_PUBLIC_URL=http://localhost:3001 REALTIME_PUBLIC_URL=ws://localhost:8095/ws pnpm dev`.
In Compose (`task up`) it runs at http://localhost:4000.

## Configuration

Environment only; Compose fills these from `.env` (see `.env.example`).

| Variable | Default | |
| --- | --- | --- |
| `CORE_API_URL` | required | Core API base URL, e.g. `http://core-api:8080` |
| `MARTIN_PUBLIC_URL` | required | Martin as the browser reaches it; `mapConfig` builds TileJSON URLs from it |
| `MARTIN_BASEMAP` | `false` | `true` once `task basemap` has run: `mapConfig` then lists Martin's `basemap` source |
| `REALTIME_PUBLIC_URL` | required | Realtime's WebSocket URL as the browser reaches it (`ws://` or `wss://`), served as `clientConfig.realtimeUrl` |
| `CORS_ORIGINS` | none | Comma-separated browser origins allowed to call `/graphql` and `/auth/*` with credentials |
| `PORT` | `4000` | |
| `CORE_API_TIMEOUT_MS` | `5000` | Per core API request |
| `NODE_ENV` | | `production` turns off introspection, Sandbox and stack traces |
| `LOG_LEVEL` | `info` | `trace` … `fatal`, or `silent` |
| `RATE_LIMIT_PER_MINUTE` | `60` | Requests per minute per client IP to `/auth/*`, and GraphQL mutations per minute per IP |
| `REDIS_ADDR` | `localhost:6379` | Redis `host:port` for the shared rate-limit counters |
| `REDIS_PASSWORD` | none | |
| `TRUSTED_PROXIES` | none | Comma-separated IPs, CIDRs or `loopback`/`linklocal`/`uniquelocal`; `X-Forwarded-For` sets the client IP only for requests from these |

Logs are JSON lines on stdout (pino). Every request gets an `x-request-id` (the caller's, if it sends a sane one, otherwise a UUID). The ID is logged, returned in the response header and forwarded to the core API. `SIGTERM`/`SIGINT` stop accepting connections and let in-flight requests finish.

## Sessions

The core API owns sign-in and sessions ([ADR-0006](../../docs/adr/0006-identity.md)); the browser only talks to the BFF.

- **`/auth/*`** is proxied to the core API as is: `GET /auth/login/{discord|twitch}` (redirect to the provider), `GET /auth/callback/{provider}`, `POST /auth/logout` and `POST /auth/dev-login` (404 unless the core API has `AUTH_DEV_LOGIN=true`). Redirects are not followed; status, `Location` and `Set-Cookie` pass through. The BFF sends `X-Forwarded-Host`, `X-Forwarded-Proto` and `X-Forwarded-For`; the core API builds its OAuth redirect URI from `PUBLIC_BASE_URL`, which should be the BFF's public origin. A `Location` pointing at `CORE_API_URL` is made relative so the browser stays on the BFF.
- **`X-Audionekt-Client: bff`** is sent on every GraphQL-driven core API call. The `/auth/*` proxy passes the browser's header through but never adds it, so `POST /auth/logout` and `POST /auth/dev-login` need the header from the client. A custom header forces a CORS preflight, which only `CORS_ORIGINS` pass.
- **Session cookie:** only `AUDIONEKT_SESSION` is forwarded from the browser, on every core API call; other cookies stay with the BFF. Each GraphQL request builds its own client and DataLoaders, so cached data never crosses users.
- **CORS:** `CORS_ORIGINS` (plus Apollo Sandbox outside production) with `credentials: true`. Apollo's CSRF prevention stays on: GraphQL requests need `content-type: application/json` or an `apollo-require-preflight` header.
- **Rate limit:** `RATE_LIMIT_PER_MINUTE` per client IP for `/auth/*` (`429` with `Retry-After`) and for GraphQL mutations (`RATE_LIMITED` error, HTTP 429). It is a one-minute sliding window in Redis (`REDIS_ADDR`, `REDIS_PASSWORD`), one Lua script per request, so the limit holds across BFF instances. The client IP is the TCP peer, or the `X-Forwarded-For` client when the request came through a proxy listed in `TRUSTED_PROXIES`; otherwise that header is ignored. **If Redis is down the limiter fails open**: requests are allowed, a warning is logged once per outage and `bff_rate_limit_fail_open_total` on `GET /metrics` counts them. Losing rate limiting for a while is better than losing sign-in and every mutation.
- **Core API errors:** `401` becomes `UNAUTHENTICATED` and `403` becomes `FORBIDDEN` (in addition to the mapping under [Guardrails and errors](#guardrails-and-errors)).

Trying it locally with `AUTH_DEV_LOGIN=true` in `.env`, from a shell:

```sh
curl -c jar -H 'content-type: application/json' -H 'x-audionekt-client: bff' \
  -d '{"handle":"arun"}' http://localhost:4000/auth/dev-login
curl -b jar -H 'content-type: application/json' -d '{"query":"{ viewer { handle features { diyShows } } }"}' \
  http://localhost:4000/graphql
```

In Apollo Sandbox (`http://localhost:4000/graphql`, which includes cookies by default), run the dev login from the devtools console, then query `viewer`:

```js
await fetch("/auth/dev-login", { method: "POST", headers: { "content-type": "application/json", "x-audionekt-client": "bff" }, body: JSON.stringify({ handle: "arun" }) });
```

## Generated code

`src/generated` is committed and produced by `task gen`. Never edit it by hand. CI fails if it is out of date.

- `graphql.ts`: schema types and typed `Resolvers` (GraphQL Code Generator).
- `core-api.ts`: core API `paths` types from [`packages/contracts/openapi/core-api.json`](../../packages/contracts/openapi/core-api.json) (openapi-typescript). `src/coreApi.ts` wraps them in an `openapi-fetch` client.
- `schema.ts`: the SDL as a string, so the image needs no contract files at runtime.

## Guardrails and errors

- **Depth:** at most 8 nested fields per operation, fragments included. Introspection fields don't count.
- **Page size:** `first` must be from 0 to 200 wherever it appears, inline or via variables. Otherwise the request fails with `BAD_USER_INPUT`.
- **Introspection and Sandbox:** only outside production.
- **Core API errors:**
  - A `400` problem+json becomes `BAD_USER_INPUT`, carrying the core API's `detail` (and `parameter` when it names one).
  - A `404` on a single lookup (`place`, `venue`, `show`, …) becomes `null`.
  - Anything else becomes `INTERNAL_SERVER_ERROR` with the message `Internal server error`. The cause is logged, never returned.

## Resolvers

Resolvers return core API objects (`src/models.ts`, wired up as codegen `mappers`); field resolvers rename the few fields that differ (`postal_code`, `distance_m`, lower-case categories).

| Field | Core API |
| --- | --- |
| `viewer` | `GET /me` with the session cookie; null on `401` (signed out) |
| `user(id)` | Batched `GET /users?ids=` (DataLoader); null for an unknown, malformed or hidden id |
| `userByHandle(handle)` | `GET /users/by-handle/{handle}`; null on `404`. Primes the `user` loader |
| `nearestMetro(point)` | `GET /metros/nearest?lat&lng`; null beyond 150 km |
| `metro(slug)` | `GET /metros/{slug}` |
| `Metro.neighborhoods` | `GET /metros/{slug}/neighborhoods`, with `geometry=true` only when the query selects `boundary` |
| `places(area, categories, first, after)` | `GET /places` |
| `place(id)` | `GET /places/{id}` |
| `venues(area, hasUpcomingShows, first, after)` | `GET /venues` |
| `venue(id)` | `GET /venues/{id}` |
| `Venue.shows` | Default window: batched `GET /shows?venue_ids=` (DataLoader). With `window`, `statuses` or `after`: `GET /shows?venue_ids=<this venue>`, one call per venue |
| `shows(area, window, genres, statuses, first, after)` | `GET /shows` |
| `show(id)` | `GET /shows/{id}`, whatever its status |
| `Show.venue` | The summary embedded in the show when only `id`, `name` and `location` are selected; otherwise batched `GET /venues?ids=` (DataLoader) |
| `mapConfig` | none: built from `MARTIN_PUBLIC_URL` and `MARTIN_BASEMAP` |
| `User.friendship` | `GET /friends` and `GET /friends/requests` both ways, every page, once per request; null signed out |
| `User.bio`, `roles`, `genres`, `links` | From the profile; on users embedded in friends, requests and blocks, batched `GET /users?ids=` |
| `Viewer.friends`, `incomingRequests`, `outgoingRequests`, `blocks` | `GET /friends`, `GET /friends/requests?direction=`, `GET /blocks` |
| `updateProfile` | `PATCH /me` |
| `sendFriendRequest`, `acceptFriendRequest`, `declineFriendRequest`, `cancelFriendRequest`, `removeFriend` | `POST /friends/requests`, `POST /friends/requests/{id}/accept`, `POST …/decline`, `DELETE /friends/requests/{id}`, `DELETE /friends/{userId}` |
| `blockUser`, `unblockUser` | `POST /blocks`, `DELETE /blocks/{userId}` |
| `Show.location`, `locationPrecision` | Passed through from the core API, which picks the exact or jittered point per viewer. Never derived or rounded here |
| `Show.host` | Batched `GET /users?ids=` (DataLoader); null for ingested shows |
| `Show.visibility` | `PUBLIC` for ingested shows; the host's setting on shows from `Viewer.hostedShows` and the show mutations; otherwise null |
| `waiver` | `GET /shows/waiver`; null when the `diy-shows` flag is off for the viewer |
| `Viewer.hostedShows` | `GET /me/shows`, then batched `GET /shows?ids=` for the viewer's view of each; empty when the flag is off |
| `createShow`, `updateShow`, `cancelShow` | `POST /shows`, `PATCH /shows/{id}`, `POST /shows/{id}/cancel`, then `GET /shows?ids=` for the returned show |
| `isSaved` on `Show`, `Venue`, `Place` | `GET /me/saved?type=`, every page, once per type per request; false signed out |
| `Viewer.saved(type)` | `GET /me/saved`, then batched `GET /shows?ids=`, `/venues?ids=` and `/places?ids=` for the items |
| `Viewer.submissions`, `claims` | `GET /me/submissions`, `GET /me/claims` |
| `Place.description`, `claimedAt` | On every place row the core API returns (lists and detail); no extra call |
| `PlaceSubmission.place`, `PlaceClaim.place` | Batched `GET /places?ids=` (DataLoader) |
| `save`, `unsave` | `PUT` / `DELETE /me/saved/{type}/{id}`, then the item through its loader |
| `submitPlace`, `claimPlace`, `updatePlace` | `POST /places/submissions`, `POST /places/{id}/claims`, `PATCH /places/{id}` |
| `moderationQueue.submissions`, `claims` | `GET /places/submissions/pending`, `GET /places/claims/pending` |
| `Viewer.notifications`, `unreadNotificationCount` | `GET /me/notifications`, `GET /me/notifications/unread-count` |
| `Notification.subject` | Batched `GET /users?ids=` (friend kinds) or `GET /shows?ids=` (show kinds) through the loaders; null when the viewer can't see it |
| `markNotificationRead`, `markAllNotificationsRead` | `POST /me/notifications/{id}/read`, `POST /me/notifications/read-all`; both return the `Viewer` |
| `clientConfig` | none: `realtimeUrl` is `REALTIME_PUBLIC_URL` |
| `approveSubmission`, `rejectSubmission`, `approveClaim`, `rejectClaim` | `POST /places/submissions/{id}/approve` (or `/reject`), `POST /places/claims/{id}/approve` (or `/reject`) |

- **Areas:** `AreaInput` is `@oneOf`, so GraphQL rejects more than one kind. `near` becomes `near=lat,lng&radius_m`, `bbox` becomes `bbox=minLng,minLat,maxLng,maxLat`, and `neighborhood` becomes `neighborhood` (plus `metro`).
- **Paging:** `first` becomes `limit` and `after` becomes `cursor`. The core API's `next_cursor` becomes `pageInfo.endCursor`, and `hasNextPage` is whether it is set. `first: 0` returns an empty page without calling the core API.
- **DataLoader:** every request gets its own loaders (`src/loaders.ts`), so nothing is cached across requests. `venues(first: 50) { nodes { shows { nodes { name } } } }` is two core API calls: `/venues`, then one `/shows?venue_ids=…&limit=200` for all 50 venues. The batch keeps paging only while some venue might have more shows than it needs.
- **Argumented `Venue.shows` is per venue.** A `window`, `statuses` or `after` on a nested `Venue.shows` costs one core API call per venue in the page, because the core API pages one show list at a time. Prefer top-level `shows(area: …)` for that.
- **Batched paging:** batched `Venue.shows` knows `hasNextPage` from the batch. Its `endCursor` needs one more call for that venue, made only when `endCursor` is selected and another page exists.
- **Friendship is batched.** The core API has no per-user friendship lookup, so the first `User.friendship` in a request loads the viewer's friends and pending requests (200 per page) and every other user is answered from that. After a mutation the changed user's state is primed and the rest reloaded.
- **Mutation errors:** expected failures are result-union members implementing `UserError`: `HandleTakenError` (`409` on `PATCH /me`), `InvalidInputError` (`400`, with the input field), `NotFoundError` (`404`, a malformed id, or a request id that isn't the viewer's to decline or cancel), `BlockedError` and `FriendshipConflictError` (a `409`, told apart by the viewer's current relationships). Signed out (`401`) and everything else stay top-level errors.
- **Show mutations** check `GET /me` first: with the `diy-shows` flag off they return `FeatureDisabled` without calling the show endpoints. A missing or outdated waiver and bad input are `InvalidInputError`, someone else's or an unknown show is `NotFoundError`, and editing a cancelled show is `ShowCancelledError`.
- **Saved state is batched.** Every `isSaved` of a type in a request is one `GET /me/saved?type=&ids=` for just those ids (200 at a time), however many items the viewer saved. `places(first: 50) { nodes { isSaved } }` is two core API calls. `save` and `unsave` clear it.
- **Places and moderation:** a likely duplicate (`409` with `existing_place_id`) is `DuplicatePlaceError` with the existing place. A repeat claim, or a claim on a place the viewer already manages, is `ClaimConflictError`. Reviewing something already reviewed is `ReviewConflictError`. The BFF doesn't check who is an admin or a manager: the core API's `403` becomes a top-level `FORBIDDEN`, for `moderationQueue`, the review mutations and `updatePlace`.
- **Notifications** are created by the core API; the BFF only reads and marks them. A subject resolves through the same `user` and `show` loaders as everywhere else, so 50 notifications cost one `/me/notifications`, one `/users?ids=` and one `/shows?ids=`, and a user or show the viewer can no longer see (blocked, hidden) makes `subject` null. `markNotificationRead` on someone else's or an unknown notification is `NotFoundError`. Both mutations return the `Viewer`, so a client can select `unreadNotificationCount` in the same request.
- **Scalars:** `DateTime` is passed through with its offset (e.g. `2030-01-15T20:00:00-06:00`); `Date` is `YYYY-MM-DD`, a show's local date.
- **Logging:** every core API call is logged at `info` as `core API call` with method, path and query, status and duration, under the request's `requestId`.
- **Map config:** TileJSON URLs are `MARTIN_PUBLIC_URL/<source>`. Zoom ranges and attribution match the `tiles.*` functions: `venues` and `places` are zoom 10–16, `© OpenStreetMap contributors, Overture Maps Foundation`. `neighborhoods` is zoom 8–16, `City of Chicago`. `basemap` is zoom 0–15, `Protomaps, © OpenStreetMap contributors`.

## Tests

Vitest, in `test/`. The tests start the BFF on a free port against `FakeCoreApi`, a local HTTP server that records requests. They never call the real stack or anything off the machine. `test/rateLimit.test.ts` runs the Redis limiter against a Testcontainers Redis (`redis:8.8-alpine`, the Compose image); the other tests swap in a limiter that allows everything. Fixtures are typed with the generated core API schemas, so a contract change breaks them at compile time.

Against the real stack, `task test:stack` asks the running BFF for Logan Square record stores (seeded by ingestion's fixtures) and checks that they come back with their sources. With `AUTH_DEV_LOGIN=true` (as in CI) it also dev-logs in through `/auth/dev-login` and checks that `viewer` returns that user, and null without the cookie. It runs in CI's `infra / stack smoke test`; Vitest stays offline.
