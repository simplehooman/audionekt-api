# BFF conventions

Extends the root [AGENTS.md](../../AGENTS.md) for TypeScript code under `apps/bff`.

## JSDoc on types

Document every hand-written TypeScript type in `apps/bff` (`interface`, `type`, `class`, `enum`) — excluding generated code under `src/generated/` — with:

- A concise JSDoc comment (`/** ... */`) on the type explaining what it represents.
- A concise one-line JSDoc comment on each property or member.

Example:

```ts
/** Per-request GraphQL execution context shared across resolvers and DataLoaders. */
export interface Context {
  /** Typed core API client configured with the viewer's forwarded session cookie. */
  coreApi: CoreApiClient;
  /** Request-scoped DataLoaders for batching core API lookups. */
  loaders: Loaders;
}
```
