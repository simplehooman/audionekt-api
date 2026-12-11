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
import { authProxy } from "./authProxy.js";
import type { Config } from "./config.js";
import type { Context } from "./context.js";
import { createCoreApi, sessionFrom } from "./coreApi.js";
import { createLoaders } from "./loaders.js";
import type { Resolvers } from "./generated/graphql.js";
import { typeDefs } from "./generated/schema.js";
import { depthLimit, firstLimit } from "./limits.js";
import type { Logger } from "./logger.js";
import { RateLimiter, rateLimitMutations, rateLimitRequests } from "./rateLimit.js";
import { resolvers as defaultResolvers } from "./resolvers.js";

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
}

export async function createBff({ config, log, resolvers = defaultResolvers, fetch = globalThis.fetch }: BffOptions): Promise<Bff> {
  const app = express();
  app.disable("x-powered-by");
  const httpServer = http.createServer(app);
  const limiter = new RateLimiter(config.rateLimitPerMinute);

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
    stop: () => apollo.stop(),
  };
}
