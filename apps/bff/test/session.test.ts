import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import { createLogger } from "../src/logger.ts";
import { sessionFrom, toGraphQLError } from "../src/coreApi.ts";
import { RateLimiter, rateLimitMutations } from "../src/rateLimit.ts";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

const core = new FakeCoreApi();
let coreUrl: string;
let bff: RunningBff;

const ALICE = "11111111-1111-4111-8111-111111111111";
const BOB = "22222222-2222-4222-8222-222222222222";

function profile(id: string, handle: string) {
  return { id, handle, display_name: handle.toUpperCase(), bio: null, avatar_url: null, roles: ["producer"], genres: ["house"], links: [] };
}

function me(id: string, handle: string) {
  return { ...profile(id, handle), is_admin: false, created_at: "2030-01-01T00:00:00Z", features: { "diy-shows": true } };
}

function sessionOf(request: RecordedRequest): string | undefined {
  return sessionFrom(request.headers.cookie);
}

beforeAll(async () => {
  coreUrl = await core.start();
  bff = await startBff(testConfig({ coreApiUrl: coreUrl }));
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

afterEach(() => {
  core.routes.clear();
  core.requests.length = 0;
});

describe("/auth proxy", () => {
  it("passes dev login through with its body, session cookie and Set-Cookie", async () => {
    core.routes.set("/auth/dev-login", () => ({
      status: 200,
      body: me(ALICE, "alice"),
      headers: { "set-cookie": ["AUDIONEKT_SESSION=abc123; Path=/; HttpOnly; SameSite=Lax", "other=1; Path=/"] },
    }));
    const response = await fetch(`${bff.url}/auth/dev-login?x=1`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-audionekt-client": "bff",
        cookie: "tracking=zzz; AUDIONEKT_SESSION=old; theme=dark",
        "x-request-id": "req-auth",
      },
      body: JSON.stringify({ handle: "alice" }),
    });
    expect(response.status).toBe(200);
    expect(await response.json()).toMatchObject({ id: ALICE, handle: "alice" });
    expect(response.headers.getSetCookie()).toEqual([
      "AUDIONEKT_SESSION=abc123; Path=/; HttpOnly; SameSite=Lax",
      "other=1; Path=/",
    ]);

    const [request] = core.requests;
    expect(request?.method).toBe("POST");
    expect(request?.path).toBe("/auth/dev-login");
    expect(request?.query.get("x")).toBe("1");
    expect(request?.body).toBe('{"handle":"alice"}');
    expect(request?.headers).toMatchObject({
      "content-type": "application/json",
      "x-audionekt-client": "bff",
      cookie: "AUDIONEKT_SESSION=old",
      "x-request-id": "req-auth",
      "x-forwarded-proto": "http",
    });
    expect(request?.headers["x-forwarded-host"]).toBe(new URL(bff.url).host);
    expect(request?.headers["x-forwarded-for"]).toBeDefined();
  });

  it("never adds X-Audionekt-Client, so the core API still rejects a bare cross-site POST", async () => {
    core.routes.set("/auth/logout", (request) =>
      request.headers["x-audionekt-client"] === "bff" ? { status: 204 } : { status: 403, body: { status: 403 } },
    );
    const bare = await fetch(`${bff.url}/auth/logout`, { method: "POST", headers: { cookie: "AUDIONEKT_SESSION=s1" } });
    expect(bare.status).toBe(403);
    const fromBff = await fetch(`${bff.url}/auth/logout`, {
      method: "POST",
      headers: { cookie: "AUDIONEKT_SESSION=s1", "x-audionekt-client": "bff" },
    });
    expect(fromBff.status).toBe(204);
    expect(core.requests.map(sessionOf)).toEqual(["s1", "s1"]);
  });

  it("passes redirects through without following them, keeping the browser on the BFF", async () => {
    core.routes.set("/auth/login/discord", () => ({
      status: 302,
      headers: { location: "https://discord.com/oauth2/authorize?client_id=1&state=xyz" },
    }));
    core.routes.set("/auth/callback/discord", () => ({
      status: 302,
      headers: { location: `${coreUrl}/after?ok=1`, "set-cookie": "AUDIONEKT_SESSION=new; Path=/; HttpOnly" },
    }));

    const login = await fetch(`${bff.url}/auth/login/discord`, { redirect: "manual" });
    expect(login.status).toBe(302);
    expect(login.headers.get("location")).toBe("https://discord.com/oauth2/authorize?client_id=1&state=xyz");

    const callback = await fetch(`${bff.url}/auth/callback/discord?code=c&state=xyz`, { redirect: "manual" });
    expect(callback.status).toBe(302);
    expect(callback.headers.get("location")).toBe("/after?ok=1");
    expect(callback.headers.getSetCookie()).toEqual(["AUDIONEKT_SESSION=new; Path=/; HttpOnly"]);
    expect(core.requests[1]?.query.get("code")).toBe("c");
  });

  it("passes the core API's 404 through when dev login is disabled", async () => {
    const response = await fetch(`${bff.url}/auth/dev-login`, {
      method: "POST",
      headers: { "content-type": "application/json", "x-audionekt-client": "bff" },
      body: "{}",
    });
    expect(response.status).toBe(404);
  });

  it("is 502 when the core API is unreachable", async () => {
    const down = await startBff(testConfig({ coreApiUrl: "http://127.0.0.1:1" }));
    try {
      const response = await fetch(`${down.url}/auth/login/discord`, { redirect: "manual" });
      expect(response.status).toBe(502);
    } finally {
      await down.bff.stop();
    }
  });

  it("rate-limits per client IP", async () => {
    core.routes.set("/auth/login/discord", () => ({ status: 302, headers: { location: "https://discord.com/" } }));
    const limited = await startBff(testConfig({ coreApiUrl: coreUrl, rateLimitPerMinute: 2 }));
    try {
      const statuses = [];
      for (let i = 0; i < 3; i++) statuses.push((await fetch(`${limited.url}/auth/login/discord`, { redirect: "manual" })).status);
      expect(statuses).toEqual([302, 302, 429]);
      const blocked = await fetch(`${limited.url}/auth/login/discord`, { redirect: "manual" });
      expect(Number(blocked.headers.get("retry-after"))).toBeGreaterThan(0);
      // GraphQL queries are not limited.
      expect((await limited.graphql("{ __typename }")).status).toBe(200);
    } finally {
      await limited.bff.stop();
    }
  });
});

describe("session forwarding", () => {
  it("forwards only the session cookie and X-Audionekt-Client on every core API call", async () => {
    core.routes.set("/me", () => ({ status: 200, body: me(ALICE, "alice") }));
    core.routes.set("/users", () => ({ status: 200, body: { items: [profile(BOB, "bob")] } }));
    const { body } = await bff.graphql(`{ viewer { handle } user(id: "${BOB}") { handle } }`, undefined, {
      cookie: "a=1; AUDIONEKT_SESSION=s-alice; b=2",
    });
    expect(body.errors).toBeUndefined();
    expect(core.requests).toHaveLength(2);
    for (const request of core.requests) {
      expect(request.headers.cookie).toBe("AUDIONEKT_SESSION=s-alice");
      expect(request.headers["x-audionekt-client"]).toBe("bff");
    }
  });

  it("sends no cookie when signed out, and drops a malformed session", async () => {
    core.routes.set("/me", () => ({ status: 401, body: { status: 401 } }));
    await bff.graphql("{ viewer { id } }");
    await bff.graphql("{ viewer { id } }", undefined, { cookie: "AUDIONEKT_SESSION=bad\tvalue" });
    expect(core.requests.map((request) => request.headers.cookie)).toEqual([undefined, undefined]);
  });

  it("allows credentialed CORS for the configured origins only", async () => {
    for (const path of ["/graphql", "/auth/logout"]) {
      const preflight = (origin: string) =>
        fetch(`${bff.url}${path}`, {
          method: "OPTIONS",
          headers: {
            origin,
            "access-control-request-method": "POST",
            "access-control-request-headers": "content-type,x-audionekt-client",
          },
        });
      const allowed = await preflight("http://localhost:3000");
      expect(allowed.headers.get("access-control-allow-origin")).toBe("http://localhost:3000");
      expect(allowed.headers.get("access-control-allow-credentials")).toBe("true");
      const evil = await preflight("https://evil.example");
      expect(evil.headers.get("access-control-allow-origin")).toBeNull();
    }
    expect(core.requests).toHaveLength(0);
  });

  it("keeps Apollo's CSRF prevention on", async () => {
    const response = await fetch(`${bff.url}/graphql?query=${encodeURIComponent("{ __typename }")}`);
    expect(response.status).toBe(400);
    expect(await response.text()).toContain("CSRF");
  });
});

describe("viewer", () => {
  it("is null when signed out", async () => {
    core.routes.set("/me", () => ({ status: 401, body: { status: 401, title: "Unauthorized" } }));
    const { body } = await bff.graphql("{ viewer { id handle } }");
    expect(body).toEqual({ data: { viewer: null } });
  });

  it("returns the signed-in user's profile and features", async () => {
    core.routes.set("/me", () => ({
      status: 200,
      body: {
        ...me(ALICE, "alice"),
        bio: "hi",
        avatar_url: "https://img.example/a.png",
        roles: ["producer", "dj"],
        links: [{ label: "Bandcamp", url: "https://alice.bandcamp.com" }],
        is_admin: true,
      },
    }));
    const { body } = await bff.graphql(
      "{ viewer { id handle displayName bio avatarUrl roles genres links { label url } isAdmin createdAt features { diyShows } user { handle } } }",
      undefined,
      { cookie: "AUDIONEKT_SESSION=s-alice" },
    );
    expect(body.data?.viewer).toEqual({
      id: ALICE,
      handle: "alice",
      displayName: "ALICE",
      bio: "hi",
      avatarUrl: "https://img.example/a.png",
      roles: ["PRODUCER", "DJ"],
      genres: ["house"],
      links: [{ label: "Bandcamp", url: "https://alice.bandcamp.com" }],
      isAdmin: true,
      createdAt: "2030-01-01T00:00:00Z",
      features: { diyShows: true },
      user: { handle: "alice" },
    });
  });

  it("surfaces other core API failures", async () => {
    core.routes.set("/me", () => ({ status: 500, body: { status: 500 } }));
    const { body } = await bff.graphql("{ viewer { id } }");
    expect(body.errors?.[0]?.extensions?.code).toBe("INTERNAL_SERVER_ERROR");
  });
});

describe("users", () => {
  it("batches user lookups into one core API call", async () => {
    core.routes.set("/users", (request) => ({
      status: 200,
      body: {
        items: request.query
          .getAll("ids")
          .flatMap((ids) => ids.split(","))
          .filter((id) => id === ALICE || id === BOB)
          .map((id) => profile(id, id === ALICE ? "alice" : "bob")),
      },
    }));
    const unknown = "33333333-3333-4333-8333-333333333333";
    const { body } = await bff.graphql(
      `{ a: user(id: "${ALICE}") { handle } b: user(id: "${BOB}") { handle displayName roles } c: user(id: "${unknown}") { handle } d: user(id: "not-a-uuid") { handle } again: user(id: "${ALICE.toUpperCase()}") { id } }`,
    );
    expect(body.data).toEqual({
      a: { handle: "alice" },
      b: { handle: "bob", displayName: "BOB", roles: ["PRODUCER"] },
      c: null,
      d: null,
      again: { id: ALICE },
    });
    expect(core.requests).toHaveLength(1);
    expect(core.requests[0]?.query.getAll("ids").sort()).toEqual([ALICE, BOB, unknown].sort());
  });

  it("finds a user by handle, and returns null for an unknown or hidden one", async () => {
    core.routes.set("/users/by-handle/bob", () => ({ status: 200, body: profile(BOB, "bob") }));
    const { body } = await bff.graphql(
      `{ bob: userByHandle(handle: "bob") { id handle } nobody: userByHandle(handle: "nobody") { id } }`,
    );
    expect(body.data).toEqual({ bob: { id: BOB, handle: "bob" }, nobody: null });
  });

  it("never serves one user's cached lookups to another", async () => {
    // The core API hides users from viewers per session (blocks), so the same id answers differently.
    core.routes.set("/users", (request) => ({
      status: 200,
      body: { items: sessionOf(request) === "s-alice" ? [profile(BOB, "bob")] : [] },
    }));
    const query = `{ first: user(id: "${BOB}") { handle } second: user(id: "${BOB}") { handle } }`;
    const [alice, carol, anonymous] = await Promise.all([
      bff.graphql(query, undefined, { cookie: "AUDIONEKT_SESSION=s-alice" }),
      bff.graphql(query, undefined, { cookie: "AUDIONEKT_SESSION=s-carol" }),
      bff.graphql(query),
    ]);
    expect(alice.body.data).toEqual({ first: { handle: "bob" }, second: { handle: "bob" } });
    expect(carol.body.data).toEqual({ first: null, second: null });
    expect(anonymous.body.data).toEqual({ first: null, second: null });
    expect(core.requests.map(sessionOf).sort()).toEqual(["s-alice", "s-carol", undefined]);
  });
});

describe("core API errors", () => {
  const log = createLogger("silent");
  it.each([
    [401, "UNAUTHENTICATED"],
    [403, "FORBIDDEN"],
    [409, "INTERNAL_SERVER_ERROR"],
  ])("maps %i to %s", (status, code) => {
    expect(toGraphQLError(new Response(null, { status }), undefined, log).extensions.code).toBe(code);
  });
});

describe("rate limits", () => {
  it("counts per key in one-minute windows", () => {
    let now = 0;
    const limiter = new RateLimiter(2, () => now);
    expect([limiter.hit("a"), limiter.hit("a"), limiter.hit("b")]).toEqual([0, 0, 0]);
    expect(limiter.hit("a")).toBe(60);
    now = 30_000;
    expect(limiter.hit("a")).toBe(30);
    now = 60_000;
    expect(limiter.hit("a")).toBe(0);
  });

  it("limits mutations, not queries", async () => {
    const limiter = new RateLimiter(1);
    const hooks = await rateLimitMutations<{ ip: string }>(limiter).requestDidStart?.({} as never);
    const run = (operation: "query" | "mutation", ip: string) =>
      hooks?.didResolveOperation?.({ operation: { operation }, contextValue: { ip } } as never);
    await run("query", "1.1.1.1");
    await run("query", "1.1.1.1");
    await run("mutation", "1.1.1.1");
    await run("mutation", "2.2.2.2");
    await expect(run("mutation", "1.1.1.1")).rejects.toMatchObject({
      extensions: { code: "RATE_LIMITED", http: { status: 429 } },
    });
  });
});
