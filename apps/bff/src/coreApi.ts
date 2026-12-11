import { GraphQLError } from "graphql";
import createClient, { type Client } from "openapi-fetch";
import type { paths } from "./generated/core-api.ts";
import type { Logger } from "./logger.ts";

/** Typed core API client, generated from packages/contracts/openapi/core-api.json. */
export type CoreApi = Client<paths>;

/** The core API's session cookie (ADR-0006). The BFF forwards it and no other cookie. */
export const SESSION_COOKIE = "AUDIONEKT_SESSION";
const SESSION_VALUE = /^[\w+/=.~-]{1,1024}$/;

/** Header params for state-changing calls. The client sends this header anyway; the generated types require it. */
export const BFF_CLIENT = { "X-Audionekt-Client": "bff" } as const;

/** The session cookie's value from a `Cookie` header, or undefined. */
export function sessionFrom(cookieHeader: string | undefined): string | undefined {
  for (const pair of cookieHeader?.split(";") ?? []) {
    const separator = pair.indexOf("=");
    if (separator === -1 || pair.slice(0, separator).trim() !== SESSION_COOKIE) continue;
    const value = pair.slice(separator + 1).trim();
    return SESSION_VALUE.test(value) ? value : undefined;
  }
  return undefined;
}

export function createCoreApi(options: {
  baseUrl: string;
  requestId: string;
  /** The caller's session cookie value, forwarded on every call. */
  session?: string | undefined;
  timeoutMs: number;
  /** Logs every core API call (method, path and query, status, duration). */
  log?: Logger;
  fetch?: typeof globalThis.fetch;
}): CoreApi {
  const fetchImpl = options.fetch ?? globalThis.fetch;
  return createClient<paths>({
    baseUrl: options.baseUrl,
    headers: {
      "x-request-id": options.requestId,
      // The core API refuses state-changing calls without it (ADR-0006).
      "x-audionekt-client": "bff",
      ...(options.session ? { cookie: `${SESSION_COOKIE}=${options.session}` } : {}),
    },
    fetch: async (request) => {
      const started = performance.now();
      const url = new URL(request.url);
      const call = { method: request.method, path: decodeURIComponent(url.pathname + url.search) };
      try {
        const response = await fetchImpl(request, { signal: AbortSignal.timeout(options.timeoutMs) });
        options.log?.info({ coreApi: { ...call, status: response.status, ms: Math.round(performance.now() - started) } }, "core API call");
        return response;
      } catch (error) {
        options.log?.warn({ coreApi: call, err: error }, "core API call failed");
        throw error;
      }
    },
  });
}

/** Result object returned by `openapi-fetch` calls against the core API. */
export interface CoreApiResult<T> {
  /** Parsed response body when the request succeeded. */
  data?: T;
  /** Parsed error payload when the request failed. */
  error?: unknown;
  /** Raw Fetch `Response` from the core API. */
  response: Response;
}

/** The response body, or the GraphQL error the client should see. */
export function unwrap<T>(result: CoreApiResult<T>, log: Logger): T {
  if (result.response.ok && result.data !== undefined) return result.data;
  throw toGraphQLError(result.response, result.error, log);
}

/** Like `unwrap`, for single lookups: a 404 is `null`. */
export function unwrapOrNull<T>(result: CoreApiResult<T>, log: Logger): T | null {
  if (result.response.status === 404) return null;
  return unwrap(result, log);
}

/** RFC 7807 / RFC 9457 problem-details payload returned by core API 400 responses. */
interface Problem {
  /** Short human-readable summary of the problem type. */
  title?: unknown;
  /** Specific explanation of this error occurrence. */
  detail?: unknown;
  /** Request parameter name associated with a validation failure. */
  parameter?: unknown;
}

/**
 * 400 problem+json → BAD_USER_INPUT with the core API's detail (and the parameter it names);
 * 401 → UNAUTHENTICATED; 403 → FORBIDDEN; anything else → INTERNAL_SERVER_ERROR, logged here
 * and never shown to the client.
 */
export function toGraphQLError(response: Response, body: unknown, log: Logger): GraphQLError {
  if (response.status === 400) {
    const problem: Problem = typeof body === "object" && body !== null ? body : {};
    const message = [problem.detail, problem.title].find((text) => typeof text === "string") ?? "Bad request";
    return new GraphQLError(message as string, {
      extensions: {
        code: "BAD_USER_INPUT",
        ...(typeof problem.parameter === "string" ? { parameter: problem.parameter } : {}),
      },
    });
  }
  if (response.status === 401) {
    return new GraphQLError("Sign in first", { extensions: { code: "UNAUTHENTICATED" } });
  }
  if (response.status === 403) {
    return new GraphQLError("Not allowed", { extensions: { code: "FORBIDDEN" } });
  }
  log.error({ status: response.status, url: response.url, body }, "core API request failed");
  return new GraphQLError("Internal server error", { extensions: { code: "INTERNAL_SERVER_ERROR" } });
}
