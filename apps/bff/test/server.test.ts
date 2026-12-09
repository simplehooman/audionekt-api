import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import { unwrapOrNull } from "../src/coreApi.js";
import type { Resolvers } from "../src/generated/graphql.js";
import { resolvers } from "../src/resolvers.js";
import { FakeCoreApi, startBff, testConfig, type RunningBff } from "./helpers.js";

const core = new FakeCoreApi();
let coreUrl: string;
let bff: RunningBff;

/** A stub `nearestMetro` that goes through the real core API client and error mapping. */
const stubbed: Resolvers = {
  ...resolvers,
  Query: {
    ...resolvers.Query,
    nearestMetro: async (_parent, { point }, { coreApi, log }) => {
      const metro = unwrapOrNull(
        await coreApi.GET("/metros/nearest", { params: { query: { lat: point.lat, lng: point.lng } } }),
        log,
      );
      return metro && { slug: metro.slug, name: metro.name, timezone: metro.timezone, center: metro.center, neighborhoods: [] };
    },
  },
};

const NEAREST = "{ nearestMetro(point: {lat: 41.88, lng: -87.63}) { slug name timezone center { lat lng } } }";

beforeAll(async () => {
  coreUrl = await core.start();
  bff = await startBff(testConfig({ coreApiUrl: coreUrl }), stubbed);
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

afterEach(() => {
  core.routes.clear();
  core.requests.length = 0;
});

describe("/healthz", () => {
  it("is ok when the core API is healthy", async () => {
    core.routes.set("/actuator/health", () => ({ status: 200, body: { status: "UP" } }));
    const response = await fetch(`${bff.url}/healthz`);
    expect(response.status).toBe(200);
    expect(await response.json()).toEqual({ status: "ok" });
    expect(response.headers.get("x-request-id")).toMatch(/^[0-9a-f-]{36}$/);
  });

  it("is 503 when the core API is unhealthy", async () => {
    core.routes.set("/actuator/health", () => ({ status: 503, body: { status: "DOWN" } }));
    const response = await fetch(`${bff.url}/healthz`);
    expect(response.status).toBe(503);
    expect(await response.json()).toEqual({ status: "unavailable", coreApi: 503 });
  });

  it("is 503 when the core API is unreachable", async () => {
    const down = await startBff(testConfig({ coreApiUrl: "http://127.0.0.1:1" }));
    try {
      const response = await fetch(`${down.url}/healthz`);
      expect(response.status).toBe(503);
      expect(await response.json()).toEqual({ status: "unavailable" });
    } finally {
      await down.bff.stop();
    }
  });
});

describe("stub query through the core API client", () => {
  it("returns core API data and forwards the request id", async () => {
    core.routes.set("/metros/nearest", () => ({
      status: 200,
      body: { slug: "chicago", name: "Chicago", timezone: "America/Chicago", center: { lat: 41.88, lng: -87.63 } },
    }));
    const response = await bff.graphql(NEAREST, undefined, { "x-request-id": "req-123" });
    expect(response.body).toEqual({
      data: {
        nearestMetro: { slug: "chicago", name: "Chicago", timezone: "America/Chicago", center: { lat: 41.88, lng: -87.63 } },
      },
    });
    expect(response.headers.get("x-request-id")).toBe("req-123");
    expect(core.requests).toHaveLength(1);
    expect(core.requests[0]?.query.get("lat")).toBe("41.88");
    expect(core.requests[0]?.headers["x-request-id"]).toBe("req-123");
  });

  it("maps a core API 404 to null", async () => {
    const response = await bff.graphql(NEAREST);
    expect(response.body).toEqual({ data: { nearestMetro: null } });
  });

  it("maps a core API 400 problem to BAD_USER_INPUT", async () => {
    core.routes.set("/metros/nearest", () => ({
      status: 400,
      contentType: "application/problem+json",
      body: { status: 400, title: "Bad Request", detail: "lat must be between -90 and 90", parameter: "lat" },
    }));
    const response = await bff.graphql(NEAREST);
    expect(response.body.data).toEqual({ nearestMetro: null });
    expect(response.body.errors).toEqual([
      expect.objectContaining({
        message: "lat must be between -90 and 90",
        path: ["nearestMetro"],
        extensions: expect.objectContaining({ code: "BAD_USER_INPUT", parameter: "lat" }),
      }),
    ]);
  });

  it("maps other core API failures to INTERNAL_SERVER_ERROR without leaking them", async () => {
    core.routes.set("/metros/nearest", () => ({ status: 500, body: { detail: "relation metros does not exist" } }));
    const response = await bff.graphql(NEAREST);
    expect(response.body.errors).toEqual([
      { message: "Internal server error", locations: expect.any(Array), path: ["nearestMetro"], extensions: { code: "INTERNAL_SERVER_ERROR" } },
    ]);
    expect(JSON.stringify(response.body)).not.toContain("relation");
  });

  it("masks unexpected resolver exceptions", async () => {
    const throwing = await startBff(testConfig(), {
      ...resolvers,
      Query: {
        ...resolvers.Query,
        metro: () => {
          throw new Error("secret connection string");
        },
      },
    });
    try {
      const response = await throwing.graphql('{ metro(slug: "chicago") { slug } }');
      expect(response.body.errors).toEqual([
        { message: "Internal server error", locations: expect.any(Array), path: ["metro"], extensions: { code: "INTERNAL_SERVER_ERROR" } },
      ]);
    } finally {
      await throwing.bff.stop();
    }
  });

  it("reports unimplemented fields as NOT_IMPLEMENTED", async () => {
    const response = await bff.graphql("{ mapConfig { layers { id } } }");
    expect(response.body.errors?.[0]?.extensions?.code).toBe("NOT_IMPLEMENTED");
  });
});

describe("guardrails", () => {
  const nested = (levels: number) => {
    // venues → nodes → shows → nodes → venue → shows → nodes → …: each step is one level.
    const steps = ["venues", "nodes", "shows", "nodes", "venue", "shows", "nodes", "venue", "shows", "nodes"];
    let query = "id";
    for (let i = levels - 1; i >= 1; i--) query = `${steps[i - 1]} { ${query} }`;
    return `{ ${query} }`;
  };

  it("accepts a query 8 levels deep", async () => {
    const response = await bff.graphql(nested(8));
    expect(response.body.errors?.[0]?.extensions?.code).toBe("NOT_IMPLEMENTED");
  });

  it("rejects a query deeper than 8 levels, including through fragments", async () => {
    const tooDeep = await bff.graphql(nested(9));
    expect(tooDeep.status).toBe(400);
    expect(tooDeep.body.errors?.[0]).toMatchObject({
      message: "Query depth 9 exceeds the maximum of 8",
      extensions: { code: "GRAPHQL_VALIDATION_FAILED" },
    });

    const viaFragments = await bff.graphql(`
      { venues { ...V } }
      fragment V on VenueConnection { nodes { shows { nodes { venue { shows { nodes { venue { ... on Venue { id } } } } } } } } }
    `);
    expect(viaFragments.body.errors?.[0]?.message).toBe("Query depth 9 exceeds the maximum of 8");
  });

  it("does not count introspection fields", async () => {
    const response = await bff.graphql(
      "{ __schema { types { fields { type { ofType { ofType { ofType { ofType { ofType { name } } } } } } } } } }",
    );
    expect(response.body.errors).toBeUndefined();
  });

  it.each([
    ["inline", "{ places(first: 201) { nodes { id } } }", undefined],
    ["a variable", "query($n: Int) { places(first: $n) { nodes { id } } }", { n: 500 }],
    ["a variable default", "query($n: Int = 201) { places(first: $n) { nodes { id } } }", undefined],
    ["a nested field", "{ venues(first: 10) { nodes { shows(first: 1000) { nodes { id } } } } }", undefined],
    ["a negative value", "{ places(first: -1) { nodes { id } } }", undefined],
  ])("rejects first over 200 passed as %s", async (_name, query, variables) => {
    const response = await bff.graphql(query, variables);
    expect(response.status).toBe(400);
    expect(response.body.errors?.[0]?.extensions?.code).toBe("BAD_USER_INPUT");
    expect(response.body.errors?.[0]?.message).toMatch(/^first must be between 0 and 200/);
  });

  it("accepts first of 200", async () => {
    const response = await bff.graphql("query($n: Int) { places(first: $n) { nodes { id } } }", { n: 200 });
    expect(response.body.errors?.[0]?.extensions?.code).toBe("NOT_IMPLEMENTED");
  });

  it("serves introspection and Sandbox outside production", async () => {
    const introspection = await bff.graphql("{ __schema { queryType { name } } }");
    expect(introspection.body.data).toEqual({ __schema: { queryType: { name: "Query" } } });
    const sandbox = await fetch(`${bff.url}/graphql`, { headers: { accept: "text/html" } });
    expect(sandbox.status).toBe(200);
    expect(await sandbox.text()).toContain("embeddable-sandbox");
  });

  it("disables introspection and Sandbox in production", async () => {
    const prod = await startBff(testConfig({ production: true }));
    try {
      const introspection = await prod.graphql("{ __schema { queryType { name } } }");
      expect(introspection.body.errors?.[0]?.extensions?.code).toBe("GRAPHQL_VALIDATION_FAILED");
      const sandbox = await fetch(`${prod.url}/graphql`, { headers: { accept: "text/html" } });
      expect(await sandbox.text()).not.toContain("embeddable-sandbox");
    } finally {
      await prod.bff.stop();
    }
  });

  it("allows only the configured CORS origins", async () => {
    const preflight = (origin: string) =>
      fetch(`${bff.url}/graphql`, {
        method: "OPTIONS",
        headers: { origin, "access-control-request-method": "POST", "access-control-request-headers": "content-type" },
      });
    expect((await preflight("http://localhost:3000")).headers.get("access-control-allow-origin")).toBe("http://localhost:3000");
    expect((await preflight("https://evil.example")).headers.get("access-control-allow-origin")).toBeNull();
  });
});
