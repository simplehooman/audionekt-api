# contracts

**Format:** GraphQL SDL and JSON Schema · **Starts:** Phase 2

The shared contracts between services:

- `graphql/schema.graphql`: the GraphQL schema the UI consumes. Schema-first: the BFF implements it and the frontend generates its types from it ([ADR-0004](../../docs/adr/0004-frontend.md)).
- `openapi/core-api.json`: the core API's OpenAPI spec, as served at `/v3/api-docs` with keys sorted. The BFF generates its typed client from it. Don't edit it by hand: the core API's `OpenApiContractTest` fails when it drifts, and `./gradlew updateOpenApi` in `services/core-api` regenerates it.
- `events/`: versioned schemas for every RabbitMQ event (e.g. `show.created.v1`). Consumers must be idempotent because RabbitMQ delivers at-least-once. See [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).

## GraphQL

Every type, field, argument, input field and enum value needs a description. Dependencies come from the repo's pnpm workspace (one lockfile at the root). From this directory:

```sh
pnpm install
pnpm test                                 # SDL validates and is fully described
pnpm diff:graphql old.graphql new.graphql # list changes, fail on breaking ones
```

### Breaking changes

CI (`.github/workflows/contracts.yml`) compares the PR's schema with the base branch using [GraphQL Inspector](https://the-guild.dev/graphql/inspector):

- **Additive changes are fine**: new types, new nullable fields, new optional arguments. New enum values are reported as dangerous but do not fail, so clients must handle values they don't know.
- **Breaking changes fail** `contracts / graphql breaking changes`: removing or renaming a type, field, argument or enum value, changing a type, making a nullable output non-null or an optional input required.

To ship a breaking change on purpose, add the `breaking-change` label to the PR and say in the description who is affected (the BFF, the frontend, saved queries) and how they migrate. Prefer deprecating with `@deprecated(reason: "...")` first and removing later.
