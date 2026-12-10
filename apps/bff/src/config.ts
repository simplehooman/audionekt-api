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
  /** NODE_ENV=production: no introspection, no Sandbox, no stack traces. */
  production: boolean;
  /** Pino log level (for example, `info` or `debug`). */
  logLevel: string;
  /** Requests per minute per client IP to /auth/* and GraphQL mutations (in memory, per process). */
  rateLimitPerMinute: number;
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
    production: env.NODE_ENV === "production",
    logLevel: oneOf(env, "LOG_LEVEL", "info", LOG_LEVELS),
    rateLimitPerMinute: integer(env, "RATE_LIMIT_PER_MINUTE", 60, 1, 100000),
  };
}

function value(env: NodeJS.ProcessEnv, name: string): string | undefined {
  const raw = env[name]?.trim();
  return raw === "" ? undefined : raw;
}

function url(env: NodeJS.ProcessEnv, name: string): string {
  const raw = value(env, name);
  if (raw === undefined) throw new Error(`${name} must be set`);
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    throw new Error(`${name} must be an http(s) URL, got ${raw}`);
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new Error(`${name} must be an http(s) URL, got ${raw}`);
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
