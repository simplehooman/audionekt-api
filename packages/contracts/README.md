# contracts

**Format:** GraphQL SDL and JSON Schema · **Starts:** Phase 2

The shared contracts between services:

- `graphql/schema.graphql`: the GraphQL schema the UI consumes. Schema-first: the BFF implements it and the frontend generates its types from it ([ADR-0004](../../docs/adr/0004-frontend.md)).
- `openapi/core-api.json`: the core API's OpenAPI spec, as served at `/v3/api-docs` with keys sorted. The BFF generates its typed client from it. Don't edit it by hand: the core API's `OpenApiContractTest` fails when it drifts, and `./gradlew updateOpenApi` in `services/core-api` regenerates it.
- `events/`: versioned JSON Schemas (draft 2020-12) for every RabbitMQ event (e.g. `show.created.v1`). See [Events](#events) and [ADR-0005](../../docs/adr/0005-messaging-and-realtime.md).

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

## Events

Every event goes to one topic exchange, **`audionekt.events`**, with the event type as the routing key. Each consumer declares its own durable queue plus a dead-letter queue (`<queue>.dlq`) and binds the routing keys it wants; producers never declare consumer queues. RabbitMQ delivers at least once, so consumers record processed event IDs and ignore repeats.

| Event | Routing key | Producer | Consumers (queue) | Phase |
| --- | --- | --- | --- | --- |
| [`notification.created` v1](events/notification.created.v1.json) | `notification.created` | core-api (outbox: Spring Modulith event publication registry) | realtime (`realtime.notifications`) | 4 |
| [`show.created` v1](events/show.created.v1.json) | `show.created` | ingestion (outbox: `ingestion_outbox` + relay) | none yet | 4 |
| [`show.updated` v1](events/show.updated.v1.json) | `show.updated` | ingestion | core-api (`core-api.show-changes`) | 4 |
| [`show.cancelled` v1](events/show.cancelled.v1.json) | `show.cancelled` | ingestion | core-api (`core-api.show-changes`) | 4 |

### Envelope

Every message body is the [`envelope.v1`](events/envelope.v1.json) object:

| Field | Type | Meaning |
| --- | --- | --- |
| `id` | UUID | Unique event ID; consumers dedupe on it |
| `type` | string | Event type, same as the routing key |
| `version` | integer | Version of the `data` schema |
| `occurred_at` | RFC 3339 UTC | When the change happened |
| `producer` | `core-api` or `ingestion` | Publishing service |
| `data` | object | The event's payload, defined by `<type>.v<version>.json` |

`show.updated` carries only the fields that changed (`status`, `starts_at`), each as `{ "from": ..., "to": ... }`. A change to `cancelled` is a `show.cancelled` event instead.

### No locations, no private data

Events never carry a location or private data: only IDs and safe display fields (a handle, a show name). Consumers and clients fetch details through the core API or GraphQL, where visibility rules apply. `pnpm check:events` fails if any schema has a field named like a location (`location`, `lat`, `lng`, `latitude`, `longitude`, `point`, `geo`, `coordinates`, in any naming style).

### Files and checks

- `events/<type>.v<version>.json`: the schema. Event schemas extend the envelope (`allOf` + `unevaluatedProperties: false`) and pin `type` and `version`.
- `events/examples/<type>.v<version>.json`: one valid example per schema.
- `events/invalid/<type>.v<version>.<case>.json`: messages the schema must reject.

```sh
pnpm check:events   # schemas compile, no location fields, examples validate, invalid cases are rejected
```

CI runs it as `contracts / event schemas`.

### Versioning and breaking changes

- **Additive changes stay in the same version:** a new optional field, or a new value where the schema says consumers must accept unknown values (e.g. a notification `kind`).
- **Breaking changes need a new version:** removing, renaming or retyping a field, making a field required, or narrowing allowed values. Add `<type>.v<n+1>.json` with its example, keep the old version, and have the producer publish both versions (same routing key, distinguished by `version`) until every consumer has moved. Then remove the old one.
- Consumers ignore versions they don't know rather than failing (they still ack them).
