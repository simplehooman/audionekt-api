import { randomUUID } from "node:crypto";
import type { ApolloServerPlugin } from "@apollo/server";
import type { RequestHandler } from "express";
import { GraphQLError } from "graphql";
import type { Redis } from "ioredis";
import { Counter } from "prom-client";
import type { Logger } from "./logger.ts";

/** Counts requests per key against a shared limit. */
export interface RateLimiter {
  /** Counts one request for [key]; resolves to how many seconds to wait when over the limit, otherwise 0. */
  hit(key: string): Promise<number>;
}

/** Lets every request through; for tests that don't exercise rate limiting. */
export const allowAll: RateLimiter = { hit: () => Promise.resolve(0) };

/** Requests let through because Redis could not be reached. */
export const failOpenTotal = new Counter({
  name: "bff_rate_limit_fail_open_total",
  help: "Requests allowed without a rate-limit check because Redis was unavailable.",
});

// Sliding-window log: one sorted-set member per allowed request, scored by Redis server time so every
// BFF instance shares one clock. Returns 0 when the request is allowed, else milliseconds until the
// oldest request in the window expires. Rejected requests are not recorded.
const SLIDING_WINDOW = `
local limit = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
if redis.call('ZCARD', KEYS[1]) < limit then
  redis.call('ZADD', KEYS[1], now, ARGV[3])
  redis.call('PEXPIRE', KEYS[1], window)
  return 0
end
local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
return math.max(1, tonumber(oldest[2]) + window - now)
`;

/** Settings for a `RedisRateLimiter`. */
export interface RedisRateLimiterOptions {
  /** Redis connection shared by every BFF instance. */
  redis: Redis;
  /** Requests allowed per key in one window. */
  limit: number;
  /** Logger for the Redis-unavailable warning. */
  log: Logger;
  /** Window length in milliseconds; one minute unless a test shortens it. */
  windowMs?: number;
}

/**
 * Sliding-window limiter in Redis, so the limit holds across BFF instances. When Redis is unreachable
 * it fails open: the request is allowed, `bff_rate_limit_fail_open_total` goes up and a warning is
 * logged once per outage. A Redis blip should not take sign-in and every mutation down with it.
 */
export class RedisRateLimiter implements RateLimiter {
  private readonly redis: Redis;
  private readonly limit: number;
  private readonly log: Logger;
  private readonly windowMs: number;
  private failing = false;

  constructor({ redis, limit, log, windowMs = 60_000 }: RedisRateLimiterOptions) {
    this.redis = redis;
    this.limit = limit;
    this.log = log;
    this.windowMs = windowMs;
  }

  async hit(key: string): Promise<number> {
    let waitMs: number;
    try {
      waitMs = Number(await this.redis.eval(SLIDING_WINDOW, 1, `bff:rate-limit:${key}`, this.limit, this.windowMs, randomUUID()));
    } catch (error) {
      failOpenTotal.inc();
      if (!this.failing) this.log.warn({ err: error }, "rate limiter: Redis unavailable, allowing requests");
      this.failing = true;
      return 0;
    }
    if (this.failing) this.log.info("rate limiter: Redis reachable again");
    this.failing = false;
    return waitMs === 0 ? 0 : Math.ceil(waitMs / 1000);
  }
}

/** Express middleware: 429 problem+json once a client IP goes over the limit. */
export function rateLimitRequests(limiter: RateLimiter, scope: string): RequestHandler {
  return async (req, res, next) => {
    const retryAfter = await limiter.hit(`${scope}:${req.ip ?? "unknown"}`);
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
          const retryAfter = await limiter.hit(`mutation:${contextValue.ip}`);
          if (retryAfter === 0) return;
          throw new GraphQLError(`Too many requests; try again in ${retryAfter} s`, {
            extensions: { code: "RATE_LIMITED", retryAfter, http: { status: 429 } },
          });
        },
      };
    },
  };
}
