import { randomUUID } from "node:crypto";
import http from "node:http";
import type { AddressInfo } from "node:net";
import { ApolloServer } from "@apollo/server";
import { ApolloServerPluginDrainHttpServer } from "@apollo/server/plugin/drainHttpServer";
import { ApolloServerPluginLandingPageDisabled } from "@apollo/server/plugin/disabled";
import { ApolloServerPluginLandingPageLocalDefault } from "@apollo/server/plugin/landingPage/default";
import { unwrapResolverError } from "@apollo/server/errors";
import { expressMiddleware } from "@as-integrations/express5";
import cors from "cors";
import express from "express";
import { Redis } from "ioredis";
import { register } from "prom-client";
import { authProxy } from "./authProxy.ts";
import type { Config } from "./config.ts";
import type { Context } from "./context.ts";
import { createCoreApi, sessionFrom } from "./coreApi.ts";
import { createLoaders } from "./loaders.ts";
import type { Resolvers } from "./generated/graphql.ts";
import { typeDefs } from "./generated/schema.ts";
import { depthLimit, firstLimit } from "./limits.ts";
import type { Logger } from "./logger.ts";
import { type RateLimiter, RedisRateLimiter, rateLimitMutations, rateLimitRequests } from "./rateLimit.ts";
import { resolvers as defaultResolvers } from "./resolvers.ts";

/** Origins Apollo Sandbox runs from, allowed outside production so it can call /graphql. */
const SANDBOX_ORIGINS = ["https://sandbox.embed.apollographql.com", "https://studio.apollographql.com"];
const REQUEST_ID = /^[\w.:-]{1,128}$/;

/** Running BFF server instance wrapping Express and Apollo Server. */
export interface Bff {
  /** Underlying Node HTTP server. */
  httpServer: http.Server;
  /** Starts listening; returns the bound port (pass 0 for any free port). */
  listen(port: number): Promise<number>;
  /** Stops accepting requests, lets in-flight ones finish, then closes. */
  stop(): Promise<void>;
}

/** Dependencies and overrides accepted by `createBff`. */
export interface BffOptions {
  /** Loaded BFF runtime configuration. */
  config: Config;
  /** Root structured logger for HTTP and GraphQL events. */
  log: Logger;
  /** Optional GraphQL resolver map override for tests. */
  resolvers?: Resolvers;
  /** Optional `fetch` implementation override for tests. */
  fetch?: typeof globalThis.fetch;
  /** Optional rate limiter override for tests; defaults to the Redis one at `config.redisAddr`. */
  rateLimiter?: RateLimiter;
}

export async function createBff({
  config,
  log,
  resolvers = defaultResolvers,
  fetch = globalThis.fetch,
  rateLimiter,
}: BffOptions): Promise<Bff> {
  const app = express();
  app.disable("x-powered-by");
  // req.ip is the X-Forwarded-For client only when the request came through a trusted proxy.
  app.set("trust proxy", config.trustedProxies.length > 0 ? config.trustedProxies : false);
  const httpServer = http.createServer(app);
  const redis = rateLimiter === undefined ? await connectRedis(config, log) : undefined;
  const limiter =
    rateLimiter ?? new RedisRateLimiter({ redis: redis as Redis, limit: config.rateLimitPerMinute, log: log.child({ component: "rate-limit" }) });

  const apollo = new ApolloServer<Context>({
    typeDefs,
    resolvers,
    introspection: !config.production,
    includeStacktraceInErrorResponses: !config.production,
    validationRules: [depthLimit()],
    plugins: [
      ApolloServerPluginDrainHttpServer({ httpServer }),
      firstLimit<Context>(),
      rateLimitMutations<Context>(limiter),
      // Sandbox sends the session cookie, so `viewer` works after dev login on this origin.
      config.production ? ApolloServerPluginLandingPageDisabled() : ApolloServerPluginLandingPageLocalDefault({ includeCookies: true }),
    ],
    formatError: (formatted, error) => {
      if (formatted.extensions?.code !== "INTERNAL_SERVER_ERROR") return formatted;
      const cause = unwrapResolverError(error);
      if (!(cause instanceof Error && cause.message === "Internal server error")) {
        log.error({ err: cause, path: formatted.path }, "unexpected resolver error");
      }
      return {
        message: "Internal server error",
        ...(formatted.locations ? { locations: formatted.locations } : {}),
        ...(formatted.path ? { path: formatted.path } : {}),
        extensions: { code: "INTERNAL_SERVER_ERROR" },
      };
    },
  });
  await apollo.start();

  app.use((req, res, next) => {
    const header = req.get("x-request-id");
    const requestId = header !== undefined && REQUEST_ID.test(header) ? header : randomUUID();
    res.setHeader("x-request-id", requestId);
    res.locals.requestId = requestId;
    res.locals.log = log.child({ requestId });
    const started = performance.now();
    res.on("finish", () => {
      (res.locals.log as Logger).info(
        { method: req.method, path: req.originalUrl.split("?")[0], status: res.statusCode, ms: Math.round(performance.now() - started) },
        "request",
      );
    });
    next();
  });

  app.get("/healthz", async (_req, res) => {
    try {
      const response = await fetch(`${config.coreApiUrl}/actuator/health`, {
        headers: { "x-request-id": res.locals.requestId as string },
        signal: AbortSignal.timeout(Math.min(config.coreApiTimeoutMs, 2000)),
      });
      if (response.ok) {
        res.json({ status: "ok" });
      } else {
        res.status(503).json({ status: "unavailable", coreApi: response.status });
      }
    } catch (error) {
      (res.locals.log as Logger).warn({ err: error }, "core API health check failed");
      res.status(503).json({ status: "unavailable" });
    }
  });

  // Prometheus metrics, including bff_rate_limit_fail_open_total.
  app.get("/metrics", async (_req, res) => {
    res.type(register.contentType).send(await register.metrics());
  });

  // Credentialed CORS (the session cookie) for the configured origins only; Sandbox too outside production.
  const corsOptions = {
    origin: config.production ? config.corsOrigins : [...config.corsOrigins, ...SANDBOX_ORIGINS],
    credentials: true,
  };

  app.use(
    "/auth",
    cors(corsOptions),
    rateLimitRequests(limiter, "auth"),
    express.raw({ type: () => true, limit: "100kb" }),
    authProxy({ coreApiUrl: config.coreApiUrl, timeoutMs: config.coreApiTimeoutMs, fetch }),
  );

  app.use(
    "/graphql",
    cors(corsOptions),
    express.json({ limit: "100kb" }),
    expressMiddleware(apollo, {
      context: async ({ req, res }) => {
        const requestId = res.locals.requestId as string;
        const requestLog = res.locals.log as Logger;
        // A new client per request carries this request's session; loaders are per request, so
        // cached data never crosses users.
        const coreApi = createCoreApi({
          baseUrl: config.coreApiUrl,
          requestId,
          session: sessionFrom(req.get("cookie")),
          timeoutMs: config.coreApiTimeoutMs,
          log: requestLog,
          fetch,
        });
        return {
          requestId,
          ip: req.ip ?? "unknown",
          log: requestLog,
          config,
          coreApi,
          loaders: createLoaders(coreApi, requestLog),
        };
      },
    }),
  );

  return {
    httpServer,
    listen: (port) =>
      new Promise((resolve, reject) => {
        httpServer.once("error", reject);
        httpServer.listen(port, () => resolve((httpServer.address() as AddressInfo).port));
      }),
    stop: async () => {
      await apollo.stop();
      redis?.disconnect();
    },
  };
}

/**
 * Redis for the shared rate-limit counters. Commands fail fast instead of queueing while Redis is
 * down, so the limiter fails open right away rather than holding requests; the client keeps
 * reconnecting in the background.
 */
async function connectRedis(config: Config, log: Logger): Promise<Redis> {
  const separator = config.redisAddr.lastIndexOf(":");
  const redis = new Redis({
    host: config.redisAddr.slice(0, separator).replace(/^\[|\]$/g, ""),
    port: Number(config.redisAddr.slice(separator + 1)),
    ...(config.redisPassword === "" ? {} : { password: config.redisPassword }),
    enableOfflineQueue: false,
    maxRetriesPerRequest: 0,
    commandTimeout: 500,
    connectTimeout: 2000,
    retryStrategy: (attempt) => Math.min(attempt * 200, 2000),
    lazyConnect: true,
  });
  let down = false;
  redis.on("error", (error: Error) => {
    if (!down) log.warn({ err: error }, "Redis connection error");
    down = true;
  });
  redis.on("ready", () => {
    down = false;
  });
  // Start with a live connection when Redis is up; if not, start anyway and keep retrying.
  await redis.connect().catch(() => undefined);
  return redis;
}
