import { RedisContainer, type StartedRedisContainer } from "@testcontainers/redis";
import { Redis } from "ioredis";
import { register } from "prom-client";
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from "vitest";
import { createLogger } from "../src/logger.ts";
import { RedisRateLimiter } from "../src/rateLimit.ts";
import { FakeCoreApi, startBff, testConfig, type RunningBff } from "./helpers.ts";

// The image docker-compose.yml runs.
const REDIS_IMAGE = "redis:8.8-alpine";
const PASSWORD = "test-password";
const MUTATION = 'mutation { sendFriendRequest(userId: "00000000-0000-0000-0000-000000000001") { __typename } }';

const core = new FakeCoreApi();
let coreUrl: string;
let container: StartedRedisContainer;
let redisAddr: string;
let redis: Redis;
const running: RunningBff[] = [];

beforeAll(async () => {
  coreUrl = await core.start();
  container = await new RedisContainer(REDIS_IMAGE).withPassword(PASSWORD).start();
  redisAddr = `${container.getHost()}:${container.getMappedPort(6379)}`;
  redis = new Redis({ host: container.getHost(), port: container.getMappedPort(6379), password: PASSWORD });
}, 120_000);

afterAll(async () => {
  redis.disconnect();
  await container.stop();
  await core.stop();
});

beforeEach(async () => {
  await redis.flushall();
  core.routes.set("/auth/login/discord", () => ({ status: 302, headers: { location: "https://discord.com/" } }));
});

afterEach(async () => {
  await Promise.all(running.splice(0).map((bff) => bff.bff.stop()));
  core.routes.clear();
});

async function bffWithRedis(overrides: Parameters<typeof testConfig>[0] = {}): Promise<RunningBff> {
  const bff = await startBff(
    testConfig({ coreApiUrl: coreUrl, redisAddr, redisPassword: PASSWORD, rateLimitPerMinute: 2, ...overrides }),
    undefined,
    { rateLimiter: "redis" },
  );
  running.push(bff);
  return bff;
}

function login(bff: RunningBff, headers: Record<string, string> = {}): Promise<Response> {
  return fetch(`${bff.url}/auth/login/discord`, { redirect: "manual", headers });
}

function code(response: Awaited<ReturnType<RunningBff["graphql"]>>): unknown {
  return response.body.errors?.[0]?.extensions?.code;
}

async function failOpenCount(): Promise<number> {
  const metric = await register.getSingleMetric("bff_rate_limit_fail_open_total")?.get();
  return metric?.values[0]?.value ?? 0;
}

describe("Redis rate limiter", () => {
  it("enforces one limit across two BFF instances", async () => {
    const [a, b] = [await bffWithRedis(), await bffWithRedis()];
    const first = await a.graphql(MUTATION);
    const second = await b.graphql(MUTATION);
    expect([code(first), code(second)]).not.toContain("RATE_LIMITED");
    const third = await a.graphql(MUTATION);
    expect(third.status).toBe(429);
    expect(third.body.errors?.[0]?.extensions).toMatchObject({ code: "RATE_LIMITED", retryAfter: expect.any(Number) });
    expect(code(await b.graphql(MUTATION))).toBe("RATE_LIMITED");
    // Queries are never limited, and /auth has its own budget.
    expect((await b.graphql("{ __typename }")).status).toBe(200);
    expect((await login(b)).status).toBe(302);
  });

  it("limits /auth per client IP with Retry-After", async () => {
    const a = await bffWithRedis();
    const statuses = [];
    for (let i = 0; i < 3; i++) statuses.push((await login(a)).status);
    expect(statuses).toEqual([302, 302, 429]);
    const blocked = await login(a);
    expect(blocked.headers.get("content-type")).toContain("application/problem+json");
    const retryAfter = Number(blocked.headers.get("retry-after"));
    expect(retryAfter).toBeGreaterThan(0);
    expect(retryAfter).toBeLessThanOrEqual(60);
  });

  it("resets once the window slides past", async () => {
    const limiter = new RedisRateLimiter({ redis, limit: 2, log: createLogger("silent"), windowMs: 300 });
    expect([await limiter.hit("k"), await limiter.hit("k"), await limiter.hit("other")]).toEqual([0, 0, 0]);
    expect(await limiter.hit("k")).toBe(1);
    await new Promise((resolve) => setTimeout(resolve, 350));
    expect(await limiter.hit("k")).toBe(0);
    expect(await redis.pttl("bff:rate-limit:k")).toBeLessThanOrEqual(300);
  });

  it("fails open, counting the requests, when Redis is down", async () => {
    const down = await startBff(testConfig({ coreApiUrl: coreUrl, redisAddr: "127.0.0.1:1", rateLimitPerMinute: 1 }), undefined, {
      rateLimiter: "redis",
    });
    running.push(down);
    const before = await failOpenCount();
    const statuses = [];
    for (let i = 0; i < 3; i++) statuses.push((await login(down)).status);
    expect(statuses).toEqual([302, 302, 302]);
    expect(code(await down.graphql(MUTATION))).not.toBe("RATE_LIMITED");
    expect(code(await down.graphql(MUTATION))).not.toBe("RATE_LIMITED");
    expect((await failOpenCount()) - before).toBe(5);
    expect(await (await fetch(`${down.url}/metrics`)).text()).toContain("bff_rate_limit_fail_open_total");
  });

  it("ignores X-Forwarded-For from an untrusted peer", async () => {
    const a = await bffWithRedis();
    const statuses = [];
    for (let i = 0; i < 3; i++) statuses.push((await login(a, { "x-forwarded-for": `203.0.113.${i}` })).status);
    expect(statuses).toEqual([302, 302, 429]);
  });

  it("uses X-Forwarded-For from a trusted proxy", async () => {
    const a = await bffWithRedis({ trustedProxies: ["loopback"] });
    const statuses = [];
    for (let i = 0; i < 3; i++) statuses.push((await login(a, { "x-forwarded-for": "203.0.113.7" })).status);
    // Another client behind the same proxy has its own budget; a spoofed hop in front of it doesn't matter.
    statuses.push((await login(a, { "x-forwarded-for": "198.51.100.1, 203.0.113.8" })).status);
    expect(statuses).toEqual([302, 302, 429, 302]);
    expect(await redis.exists("bff:rate-limit:auth:203.0.113.7", "bff:rate-limit:auth:203.0.113.8")).toBe(2);
  });
});
