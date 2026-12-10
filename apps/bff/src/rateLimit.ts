import type { ApolloServerPlugin } from "@apollo/server";
import type { RequestHandler } from "express";
import { GraphQLError } from "graphql";

const WINDOW_MS = 60_000;

/**
 * Fixed one-minute windows per key, in memory. Temporary: each BFF process counts on its own and
 * forgets on restart. It moves to Redis, shared across instances, in Phase 4.
 */
export class RateLimiter {
  private readonly windows = new Map<string, { count: number; resetAt: number }>();

  constructor(
    private readonly perMinute: number,
    private readonly now: () => number = Date.now,
  ) {}

  /** Counts one request for [key]; returns how many seconds to wait when over the limit, otherwise 0. */
  hit(key: string): number {
    const now = this.now();
    if (this.windows.size > 10_000) this.sweep(now);
    let window = this.windows.get(key);
    if (window === undefined || window.resetAt <= now) {
      window = { count: 0, resetAt: now + WINDOW_MS };
      this.windows.set(key, window);
    }
    window.count += 1;
    return window.count > this.perMinute ? Math.ceil((window.resetAt - now) / 1000) : 0;
  }

  private sweep(now: number): void {
    for (const [key, window] of this.windows) if (window.resetAt <= now) this.windows.delete(key);
  }
}

/** Express middleware: 429 problem+json once a client IP goes over the limit. */
export function rateLimitRequests(limiter: RateLimiter, scope: string): RequestHandler {
  return (req, res, next) => {
    const retryAfter = limiter.hit(`${scope}:${req.ip ?? "unknown"}`);
    if (retryAfter === 0) return next();
    res
      .status(429)
      .setHeader("retry-after", String(retryAfter))
      .type("application/problem+json")
      .json({ status: 429, title: "Too Many Requests", detail: `Try again in ${retryAfter} s` });
  };
}

/** Apollo plugin: a mutation from a client IP over the limit fails with `RATE_LIMITED` (HTTP 429). */
export function rateLimitMutations<TContext extends { ip: string }>(limiter: RateLimiter): ApolloServerPlugin<TContext> {
  return {
    async requestDidStart() {
      return {
        async didResolveOperation({ operation, contextValue }) {
          if (operation?.operation !== "mutation") return;
          const retryAfter = limiter.hit(`mutation:${contextValue.ip}`);
          if (retryAfter === 0) return;
          throw new GraphQLError(`Too many requests; try again in ${retryAfter} s`, {
            extensions: { code: "RATE_LIMITED", retryAfter, http: { status: 429 } },
          });
        },
      };
    },
  };
}
