# bff

**Language:** TypeScript (Node 26, ESM, strict) · **Framework:** Apollo Server 5 on Express 5 · **Starts:** Phase 2

The GraphQL backend-for-frontend ([ADR-0001](../../docs/adr/0001-architecture.md)). It implements the contract in [`packages/contracts/graphql/schema.graphql`](../../packages/contracts/graphql/schema.graphql) and answers every query by calling the core API over REST. It owns no data.

| Path | |
| --- | --- |
| `GET /graphql` | Apollo Sandbox (outside production) |
| `POST /graphql` | GraphQL |
| `GET /healthz` | `200 {"status":"ok"}` when the core API's `/actuator/health` is up, otherwise `503` |

## Commands

From the repo root, `pnpm install` once (one workspace and lockfile for all TypeScript packages). Then from `apps/bff`:

```sh
pnpm dev     # watch mode; needs CORE_API_URL and MARTIN_PUBLIC_URL (see below)
pnpm lint    # ESLint and tsc --noEmit
pnpm test    # Vitest
pnpm gen     # regenerate src/generated (also `task gen` from the root)
pnpm build   # compile to dist/
```

Running it against the local stack outside Compose:
`CORE_API_URL=http://localhost:8080 MARTIN_PUBLIC_URL=http://localhost:3001 pnpm dev`.
In Compose (`task up`) it runs at http://localhost:4000.

## Configuration

Environment only; Compose fills these from `.env` (see `.env.example`).

| Variable | Default | |
| --- | --- | --- |
| `CORE_API_URL` | required | Core API base URL, e.g. `http://core-api:8080` |
| `MARTIN_PUBLIC_URL` | required | Martin as the browser reaches it; `mapConfig` builds TileJSON URLs from it |
| `CORS_ORIGINS` | none | Comma-separated browser origins allowed to call `/graphql` |
| `PORT` | `4000` | |
| `CORE_API_TIMEOUT_MS` | `5000` | Per core API request |
| `NODE_ENV` | | `production` turns off introspection, Sandbox and stack traces |
| `LOG_LEVEL` | `info` | `trace` … `fatal`, or `silent` |

Logs are JSON lines on stdout (pino). Every request gets an `x-request-id` (the caller's, if it sends a sane one, otherwise a UUID). The ID is logged, returned in the response header and forwarded to the core API. `SIGTERM`/`SIGINT` stop accepting connections and let in-flight requests finish.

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
- **Not yet built:** query fields without a resolver answer `NOT_IMPLEMENTED` until P2-8/P2-9.

## Tests

Vitest, in `test/`. The tests start the BFF on a free port against `FakeCoreApi`, a local HTTP server that records requests. They never call the real stack or anything off the machine.
