import http from "node:http";
import type { AddressInfo } from "node:net";
import type { Config } from "../src/config.ts";
import { createLogger } from "../src/logger.ts";
import type { Resolvers } from "../src/generated/graphql.ts";
import { allowAll, type RateLimiter } from "../src/rateLimit.ts";
import { createBff, type Bff } from "../src/server.ts";

export interface RecordedRequest {
  method: string;
  path: string;
  query: URLSearchParams;
  headers: http.IncomingHttpHeaders;
  body: string;
}

export type Route = (request: RecordedRequest) => {
  status: number;
  body?: unknown;
  contentType?: string;
  headers?: http.OutgoingHttpHeaders;
};

/** A stand-in core API on a local port that records every request it gets. */
export class FakeCoreApi {
  readonly requests: RecordedRequest[] = [];
  readonly routes = new Map<string, Route>();
  private server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? "/", "http://fake");
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk as Buffer);
    const recorded = {
      method: req.method ?? "GET",
      path: url.pathname,
      query: url.searchParams,
      headers: req.headers,
      body: Buffer.concat(chunks).toString(),
    };
    this.requests.push(recorded);
    const route = this.routes.get(url.pathname);
    const reply = route ? route(recorded) : { status: 404, body: { status: 404, title: "Not Found" } };
    res.writeHead(reply.status, { "content-type": reply.contentType ?? "application/json", ...reply.headers });
    res.end(reply.body === undefined ? undefined : JSON.stringify(reply.body));
  });

  async start(): Promise<string> {
    await new Promise<void>((resolve) => this.server.listen(0, "127.0.0.1", resolve));
    return `http://127.0.0.1:${(this.server.address() as AddressInfo).port}`;
  }

  stop(): Promise<void> {
    return new Promise((resolve) => this.server.close(() => resolve()));
  }
}

export function testConfig(overrides: Partial<Config> = {}): Config {
  return {
    port: 0,
    coreApiUrl: "http://127.0.0.1:1",
    coreApiTimeoutMs: 2000,
    corsOrigins: ["http://localhost:3000"],
    martinPublicUrl: "http://localhost:3001",
    martinBasemap: false,
    realtimePublicUrl: "ws://localhost:8095/ws",
    production: false,
    logLevel: "silent",
    rateLimitPerMinute: 1000,
    redisAddr: "127.0.0.1:1",
    redisPassword: "",
    trustedProxies: [],
    ...overrides,
  };
}

export interface RunningBff {
  url: string;
  bff: Bff;
  graphql(query: string, variables?: Record<string, unknown>, headers?: Record<string, string>): Promise<GraphQLResponse>;
}

export interface GraphQLResponse {
  status: number;
  headers: Headers;
  body: {
    data?: Record<string, unknown> | null;
    errors?: { message: string; path?: string[]; extensions?: Record<string, unknown> }[];
  };
}

/** Starts a BFF; `rateLimiter: "redis"` uses the real Redis limiter at `config.redisAddr`, otherwise none. */
export async function startBff(
  config: Config,
  resolvers?: Resolvers,
  { rateLimiter = allowAll }: { rateLimiter?: RateLimiter | "redis" } = {},
): Promise<RunningBff> {
  const bff = await createBff({
    config,
    log: createLogger("silent"),
    ...(resolvers ? { resolvers } : {}),
    ...(rateLimiter === "redis" ? {} : { rateLimiter }),
  });
  const port = await bff.listen(0);
  const url = `http://127.0.0.1:${port}`;
  return {
    url,
    bff,
    async graphql(query, variables, headers = {}) {
      const response = await fetch(`${url}/graphql`, {
        method: "POST",
        headers: { "content-type": "application/json", ...headers },
        body: JSON.stringify({ query, variables }),
      });
      return { status: response.status, headers: response.headers, body: (await response.json()) as GraphQLResponse["body"] };
    },
  };
}
