import { describe, expect, it } from "vitest";
import { loadConfig } from "../src/config.ts";

const base = {
  CORE_API_URL: "http://core-api:8080/",
  MARTIN_PUBLIC_URL: "http://localhost:3001",
  REALTIME_PUBLIC_URL: "ws://localhost:8095/ws",
};

describe("loadConfig", () => {
  it("reads defaults and trims URLs", () => {
    expect(loadConfig(base)).toEqual({
      port: 4000,
      coreApiUrl: "http://core-api:8080",
      coreApiTimeoutMs: 5000,
      corsOrigins: [],
      martinPublicUrl: "http://localhost:3001",
      martinBasemap: false,
      realtimePublicUrl: "ws://localhost:8095/ws",
      production: false,
      logLevel: "info",
      rateLimitPerMinute: 60,
      redisAddr: "localhost:6379",
      redisPassword: "",
      trustedProxies: [],
    });
  });

  it("parses every variable", () => {
    const config = loadConfig({
      ...base,
      PORT: "4100",
      CORE_API_TIMEOUT_MS: "750",
      CORS_ORIGINS: " http://localhost:3000 , https://audionekt.example ,",
      NODE_ENV: "production",
      LOG_LEVEL: "warn",
      MARTIN_BASEMAP: "true",
      REALTIME_PUBLIC_URL: "wss://audionekt.example/ws/",
      RATE_LIMIT_PER_MINUTE: "5",
      REDIS_ADDR: "redis:6380",
      REDIS_PASSWORD: "secret",
      TRUSTED_PROXIES: " loopback, 10.42.0.0/16 ,fd00::/8,192.168.1.7",
    });
    expect(config).toMatchObject({
      port: 4100,
      coreApiTimeoutMs: 750,
      corsOrigins: ["http://localhost:3000", "https://audionekt.example"],
      production: true,
      logLevel: "warn",
      martinBasemap: true,
      realtimePublicUrl: "wss://audionekt.example/ws",
      rateLimitPerMinute: 5,
      redisAddr: "redis:6380",
      redisPassword: "secret",
      trustedProxies: ["loopback", "10.42.0.0/16", "fd00::/8", "192.168.1.7"],
    });
  });

  it.each([
    [{ MARTIN_PUBLIC_URL: base.MARTIN_PUBLIC_URL, REALTIME_PUBLIC_URL: base.REALTIME_PUBLIC_URL }, "CORE_API_URL must be set"],
    [{ ...base, REALTIME_PUBLIC_URL: "" }, "REALTIME_PUBLIC_URL must be set"],
    [{ ...base, REALTIME_PUBLIC_URL: "http://localhost:8095/ws" }, "REALTIME_PUBLIC_URL must be a ws(s) URL"],
    [{ ...base, CORE_API_URL: "core-api:8080" }, "CORE_API_URL must be an http(s) URL"],
    [{ ...base, MARTIN_PUBLIC_URL: "" }, "MARTIN_PUBLIC_URL must be set"],
    [{ ...base, PORT: "http" }, "PORT must be an integer"],
    [{ ...base, PORT: "70000" }, "PORT must be an integer"],
    [{ ...base, LOG_LEVEL: "loud" }, "LOG_LEVEL must be one of"],
    [{ ...base, MARTIN_BASEMAP: "yes" }, "MARTIN_BASEMAP must be one of"],
    [{ ...base, RATE_LIMIT_PER_MINUTE: "0" }, "RATE_LIMIT_PER_MINUTE must be an integer"],
    [{ ...base, REDIS_ADDR: "redis" }, "REDIS_ADDR must be host:port"],
    [{ ...base, REDIS_ADDR: "redis:0" }, "REDIS_ADDR must be host:port"],
    [{ ...base, REDIS_ADDR: ":6379" }, "REDIS_ADDR must be host:port"],
    [{ ...base, TRUSTED_PROXIES: "proxy.internal" }, "TRUSTED_PROXIES entries must be"],
    [{ ...base, TRUSTED_PROXIES: "10.0.0.0/33" }, "TRUSTED_PROXIES entries must be"],
    [{ ...base, TRUSTED_PROXIES: "10.0.0.0/8/1" }, "TRUSTED_PROXIES entries must be"],
    [{ ...base, TRUSTED_PROXIES: "10.0.0.0/x" }, "TRUSTED_PROXIES entries must be"],
  ])("rejects bad config %#", (env, message) => {
    expect(() => loadConfig(env)).toThrow(message);
  });
});
