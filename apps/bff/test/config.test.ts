import { describe, expect, it } from "vitest";
import { loadConfig } from "../src/config.ts";

const base = { CORE_API_URL: "http://core-api:8080/", MARTIN_PUBLIC_URL: "http://localhost:3001" };

describe("loadConfig", () => {
  it("reads defaults and trims URLs", () => {
    expect(loadConfig(base)).toEqual({
      port: 4000,
      coreApiUrl: "http://core-api:8080",
      coreApiTimeoutMs: 5000,
      corsOrigins: [],
      martinPublicUrl: "http://localhost:3001",
      martinBasemap: false,
      production: false,
      logLevel: "info",
      rateLimitPerMinute: 60,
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
      RATE_LIMIT_PER_MINUTE: "5",
    });
    expect(config).toMatchObject({
      port: 4100,
      coreApiTimeoutMs: 750,
      corsOrigins: ["http://localhost:3000", "https://audionekt.example"],
      production: true,
      logLevel: "warn",
      martinBasemap: true,
      rateLimitPerMinute: 5,
    });
  });

  it.each([
    [{ MARTIN_PUBLIC_URL: base.MARTIN_PUBLIC_URL }, "CORE_API_URL must be set"],
    [{ ...base, CORE_API_URL: "core-api:8080" }, "CORE_API_URL must be an http(s) URL"],
    [{ ...base, MARTIN_PUBLIC_URL: "" }, "MARTIN_PUBLIC_URL must be set"],
    [{ ...base, PORT: "http" }, "PORT must be an integer"],
    [{ ...base, PORT: "70000" }, "PORT must be an integer"],
    [{ ...base, LOG_LEVEL: "loud" }, "LOG_LEVEL must be one of"],
    [{ ...base, MARTIN_BASEMAP: "yes" }, "MARTIN_BASEMAP must be one of"],
    [{ ...base, RATE_LIMIT_PER_MINUTE: "0" }, "RATE_LIMIT_PER_MINUTE must be an integer"],
  ])("rejects bad config %#", (env, message) => {
    expect(() => loadConfig(env)).toThrow(message);
  });
});
