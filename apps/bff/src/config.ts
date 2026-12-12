import { isIP } from "node:net";

/** BFF configuration. Everything comes from the environment (see the repo's .env.example). */
export interface Config {
  /** TCP port the HTTP server listens on. */
  port: number;
  /** Base URL of the core API, e.g. http://core-api:8080. */
  coreApiUrl: string;
  /** Timeout for one core API request, in milliseconds. */
  coreApiTimeoutMs: number;
  /** Browser origins allowed to call /graphql. */
  corsOrigins: string[];
  /** Martin as the browser reaches it; TileJSON URLs in mapConfig are built from it. */
  martinPublicUrl: string;
  /** MARTIN_BASEMAP=true: Martin serves `basemap` (after `task basemap`), so mapConfig lists it. */
  martinBasemap: boolean;
  /** Realtime's WebSocket URL as the browser reaches it (`ws://` or `wss://`), served as `clientConfig.realtimeUrl`. */
  realtimePublicUrl: string;
  /** NODE_ENV=production: no introspection, no Sandbox, no stack traces. */
  production: boolean;
  /** Pino log level (for example, `info` or `debug`). */
  logLevel: string;
  /** Requests per minute per client IP to /auth/* and GraphQL mutations, counted in Redis across instances. */
  rateLimitPerMinute: number;
  /** Redis `host:port` holding the shared rate-limit counters. */
  redisAddr: string;
  /** Redis password; empty when Redis has none. */
  redisPassword: string;
  /** Proxies (IPs, CIDRs, or `loopback`/`linklocal`/`uniquelocal`) whose `X-Forwarded-For` is trusted for the client IP. */
  trustedProxies: string[];
}

const LOG_LEVELS = ["trace", "debug", "info", "warn", "error", "fatal", "silent"];

export function loadConfig(env: NodeJS.ProcessEnv = process.env): Config {
  return {
    port: integer(env, "PORT", 4000, 1, 65535),
    coreApiUrl: url(env, "CORE_API_URL"),
    coreApiTimeoutMs: integer(env, "CORE_API_TIMEOUT_MS", 5000, 1, 60000),
    corsOrigins: (env.CORS_ORIGINS ?? "")
      .split(",")
      .map((origin) => origin.trim())
      .filter((origin) => origin !== ""),
    martinPublicUrl: url(env, "MARTIN_PUBLIC_URL"),
    martinBasemap: oneOf(env, "MARTIN_BASEMAP", "false", ["true", "false"]) === "true",
    realtimePublicUrl: url(env, "REALTIME_PUBLIC_URL", ["ws:", "wss:"], "a ws(s)"),
    production: env.NODE_ENV === "production",
    logLevel: oneOf(env, "LOG_LEVEL", "info", LOG_LEVELS),
    rateLimitPerMinute: integer(env, "RATE_LIMIT_PER_MINUTE", 60, 1, 100000),
    redisAddr: hostPort(env, "REDIS_ADDR", "localhost:6379"),
    redisPassword: env.REDIS_PASSWORD ?? "",
    trustedProxies: proxies(env, "TRUSTED_PROXIES"),
  };
}

const PROXY_NAMES = ["loopback", "linklocal", "uniquelocal"];

function proxies(env: NodeJS.ProcessEnv, name: string): string[] {
  const entries = (value(env, name) ?? "")
    .split(",")
    .map((entry) => entry.trim())
    .filter((entry) => entry !== "");
  for (const entry of entries) {
    const [address = "", prefix, ...rest] = entry.split("/");
    const family = isIP(address);
    const validPrefix =
      prefix === undefined || (/^\d{1,3}$/.test(prefix) && Number(prefix) <= (family === 6 ? 128 : 32));
    if (!PROXY_NAMES.includes(entry) && (family === 0 || !validPrefix || rest.length > 0)) {
      throw new Error(`${name} entries must be IPs, CIDRs or one of ${PROXY_NAMES.join(", ")}, got ${entry}`);
    }
  }
  return entries;
}

function hostPort(env: NodeJS.ProcessEnv, name: string, fallback: string): string {
  const raw = value(env, name) ?? fallback;
  const port = Number(raw.slice(raw.lastIndexOf(":") + 1));
  if (!raw.includes(":") || raw.startsWith(":") || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`${name} must be host:port, got ${raw}`);
  }
  return raw;
}

function value(env: NodeJS.ProcessEnv, name: string): string | undefined {
  const raw = env[name]?.trim();
  return raw === "" ? undefined : raw;
}

function url(env: NodeJS.ProcessEnv, name: string, protocols = ["http:", "https:"], kind = "an http(s)"): string {
  const raw = value(env, name);
  if (raw === undefined) throw new Error(`${name} must be set`);
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    throw new Error(`${name} must be ${kind} URL, got ${raw}`);
  }
  if (!protocols.includes(parsed.protocol)) {
    throw new Error(`${name} must be ${kind} URL, got ${raw}`);
  }
  return parsed.toString().replace(/\/+$/, "");
}

function integer(env: NodeJS.ProcessEnv, name: string, fallback: number, min: number, max: number): number {
  const raw = value(env, name);
  if (raw === undefined) return fallback;
  const parsed = Number(raw);
  if (!Number.isInteger(parsed) || parsed < min || parsed > max) {
    throw new Error(`${name} must be an integer from ${min} to ${max}, got ${raw}`);
  }
  return parsed;
}

function oneOf(env: NodeJS.ProcessEnv, name: string, fallback: string, allowed: string[]): string {
  const raw = value(env, name) ?? fallback;
  if (!allowed.includes(raw)) throw new Error(`${name} must be one of ${allowed.join(", ")}, got ${raw}`);
  return raw;
}
