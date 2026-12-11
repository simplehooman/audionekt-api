import { toGraphQLError, type CoreApiResult } from "./coreApi.js";
import type { Context } from "./context.js";
import type { InvalidInputError, NotFoundError } from "./generated/graphql.js";

/** A mutation's expected failure, tagged so its result union can tell it from the changed object. */
export type Typed<T extends { __typename?: string }> = T & { __typename: NonNullable<T["__typename"]> };

export function notFound(message: string): Typed<NotFoundError> {
  return { __typename: "NotFoundError", message };
}

/** The core API's problem+json `detail`, if any. */
export function detail(result: CoreApiResult<unknown>): string | undefined {
  const body = result.error;
  return typeof body === "object" && body !== null && "detail" in body && typeof body.detail === "string" ? body.detail : undefined;
}

/** A core API `400`, naming the GraphQL input field (`display_name` becomes `displayName`). */
export function invalidInput(result: CoreApiResult<unknown>): Typed<InvalidInputError> {
  const body = result.error as { field?: unknown } | undefined;
  const field = typeof body?.field === "string" ? body.field.replace(/_([a-z])/g, (_match, letter: string) => letter.toUpperCase()) : null;
  return { __typename: "InvalidInputError", message: detail(result) ?? "Invalid input", field };
}

/** A failure the mutation doesn't expect: a top-level GraphQL error. */
export function unexpected(result: CoreApiResult<unknown>, { log }: Context): never {
  throw toGraphQLError(result.response, result.error, log);
}

/** Result unions: errors carry `__typename`; anything else is the changed object. */
export function resolveResult<D extends string>(fallback: D) {
  return <T extends string>(value: object): T | D =>
    "__typename" in value && typeof value.__typename === "string" ? (value.__typename as T) : fallback;
}
