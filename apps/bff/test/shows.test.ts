import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const HOST = "00000000-0000-4000-8000-00000000000a";
const STRANGER = "00000000-0000-4000-8000-00000000000b";
const VENUE = "00000000-0000-4000-8000-0000000000f1";
const PRIVATE_SHOW = "00000000-0000-4000-8000-0000000000a1";
const VENUE_SHOW = "00000000-0000-4000-8000-0000000000a2";

const EXACT = { lat: 41.917654, lng: -87.701234 };
const PUBLIC_POINT = { lat: 41.9201, lng: -87.6987 };
const VENUE_POINT = { lat: 41.9, lng: -87.7 };

const host = { cookie: "AUDIONEKT_SESSION=s-host" };
const stranger = { cookie: "AUDIONEKT_SESSION=s-stranger" };

function viewerFor(request: RecordedRequest) {
  const session = request.headers.cookie?.split("=")[1];
  if (session === "s-host") return { id: HOST, diyShows: true };
  if (session === "s-stranger") return { id: STRANGER, diyShows: false };
  return undefined;
}

function me(id: string, diyShows: boolean): Schemas["MeResponse"] {
  return {
    id,
    handle: id === HOST ? "host" : "stranger",
    display_name: id === HOST ? "Host" : "Stranger",
    avatar_url: null,
    bio: null,
    roles: [],
    genres: [],
    links: [],
    is_admin: false,
    created_at: "2030-01-01T00:00:00Z",
    features: { "diy-shows": diyShows },
  };
}

function hosted(id: string, extra: Partial<Schemas["HostedShow"]> = {}): Schemas["HostedShow"] {
  const isPrivate = id === PRIVATE_SHOW;
  return {
    id,
    name: isPrivate ? "Basement" : "At the venue",
    description: "Bring earplugs",
    starts_at: "2030-02-01T21:00:00-06:00",
    ends_at: null,
    local_date: "2030-02-01",
    timezone: "America/Chicago",
    status: "scheduled",
    genre: "Punk",
    performers: ["Band"],
    ticket_url: null,
    host_user_id: HOST,
    venue: isPrivate ? null : { id: VENUE, name: "Empty Bottle", location: VENUE_POINT },
    location_exact: isPrivate ? EXACT : null,
    location_public: isPrivate ? PUBLIC_POINT : VENUE_POINT,
    visibility: "friends",
    reveal_exact_to: "nobody",
    waiver_version: isPrivate ? "v1" : null,
    waiver_accepted_at: isPrivate ? "2030-01-01T00:00:00Z" : null,
    created_at: "2030-01-01T00:00:00Z",
    updated_at: "2030-01-01T00:00:00Z",
    is_verified_venue_show: false,
    ...extra,
  };
}

/** The show as the core API serves it to [viewer]: the host gets the exact point, everyone else the public one. */
function publicShow(id: string, viewer: string | undefined, status = "scheduled"): Schemas["Show"] {
  const show = hosted(id);
  const exact = id !== PRIVATE_SHOW || viewer === HOST;
  return {
    id,
    name: show.name,
    description: show.description,
    starts_at: show.starts_at,
    ends_at: show.ends_at,
    local_date: show.local_date,
    timezone: show.timezone,
    time_tba: false,
    status,
    genre: show.genre,
    sub_genre: null,
    performers: show.performers,
    ticket_url: null,
    image_url: null,
    host_user_id: HOST,
    venue: show.venue,
    location: id === PRIVATE_SHOW ? (exact ? EXACT : PUBLIC_POINT) : VENUE_POINT,
    location_precision: exact ? "exact" : "approximate",
    is_verified_venue_show: show.is_verified_venue_show,
  };
}

let cancelled = false;

function stack() {
  core.routes.set("/me", (request) => {
    const viewer = viewerFor(request);
    return viewer ? { status: 200, body: me(viewer.id, viewer.diyShows) } : { status: 401, body: { status: 401 } };
  });
  core.routes.set("/users", (request) => ({
    status: 200,
    body: {
      items: request.query
        .getAll("ids")
        .filter((id) => id === HOST)
        .map((id) => ({ id, handle: "host", display_name: "Host", avatar_url: null, bio: null, roles: [], genres: [], links: [] })),
    },
  }));
  core.routes.set("/shows", (request) => {
    if (request.method === "POST") {
      const body = JSON.parse(request.body ?? "{}") as { venue_id?: string };
      return { status: 201, body: hosted(body.venue_id ? VENUE_SHOW : PRIVATE_SHOW) };
    }
    const viewer = viewerFor(request)?.id;
    const items = request.query.getAll("ids").map((id) => publicShow(id, viewer, cancelled ? "cancelled" : "scheduled"));
    return { status: 200, body: { items } };
  });
  core.routes.set("/shows/waiver", (request) =>
    viewerFor(request)?.diyShows ? { status: 200, body: { version: "v1", url: "https://example.com/waiver" } } : { status: 404, body: { status: 404 } },
  );
}

const SHOW_FIELDS = `
  __typename
  ... on Show { id name venue { id } location { lat lng } locationPrecision isUserCreated visibility host { handle } status }
  ... on UserError { message }
  ... on FeatureDisabled { feature }`;

async function mutate(mutation: string, session = host) {
  const invalid = mutation.startsWith("cancelShow") ? "" : "... on InvalidInputError { field }";
  const { body } = await bff.graphql(`mutation { result: ${mutation} { ${SHOW_FIELDS} ${invalid} } }`, undefined, session);
  expect(body.errors).toBeUndefined();
  return body.data?.result as Record<string, unknown>;
}

const calls = (path: string, method: string) => core.requests.filter((request) => request.path === path && request.method === method);

beforeAll(async () => {
  bff = await startBff(testConfig({ coreApiUrl: await core.start() }));
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

afterEach(() => {
  core.routes.clear();
  core.requests.length = 0;
  cancelled = false;
});

describe("createShow", () => {
  it("creates a show at a private location and passes the host's exact point through", async () => {
    stack();
    const result = await mutate(
      `createShow(input: { name: "Basement", startsAt: "2030-02-01T21:00:00-06:00", location: { lat: 41.917654, lng: -87.701234 },
         visibility: FRIENDS, revealExactTo: NOBODY, waiverVersion: "v1", description: null })`,
    );
    expect(result).toEqual({
      __typename: "Show",
      id: PRIVATE_SHOW,
      name: "Basement",
      venue: null,
      location: EXACT,
      locationPrecision: "EXACT",
      isUserCreated: true,
      visibility: "FRIENDS",
      host: { handle: "host" },
      status: "SCHEDULED",
    });
    expect(JSON.parse(calls("/shows", "POST")[0]?.body ?? "")).toEqual({
      name: "Basement",
      starts_at: "2030-02-01T21:00:00-06:00",
      location: EXACT,
      visibility: "friends",
      reveal_exact_to: "nobody",
      waiver_version: "v1",
    });
    // The location comes from the core API's view of the show, not from the host's copy.
    expect(calls("/shows", "GET")[0]?.query.getAll("ids")).toEqual([PRIVATE_SHOW]);
  });

  it("creates a show at a venue", async () => {
    stack();
    const result = await mutate(`createShow(input: { name: "At the venue", startsAt: "2030-02-01T21:00:00-06:00", venueId: "${VENUE}" })`);
    expect(result).toMatchObject({ id: VENUE_SHOW, venue: { id: VENUE }, location: VENUE_POINT, locationPrecision: "EXACT" });
    expect(JSON.parse(calls("/shows", "POST")[0]?.body ?? "")).toEqual({
      name: "At the venue",
      starts_at: "2030-02-01T21:00:00-06:00",
      venue_id: VENUE,
    });
  });

  it("returns FeatureDisabled without calling the core API when the flag is off for the viewer", async () => {
    stack();
    const input = `{ name: "x", startsAt: "2030-02-01T21:00:00-06:00", venueId: "${VENUE}" }`;
    expect(await mutate(`createShow(input: ${input})`, stranger)).toEqual({
      __typename: "FeatureDisabled",
      message: "User-created shows aren't available to you yet",
      feature: "diy-shows",
    });
    expect(await mutate(`updateShow(id: "${PRIVATE_SHOW}", input: { name: "y" })`, stranger)).toMatchObject({ __typename: "FeatureDisabled" });
    expect(await mutate(`cancelShow(id: "${PRIVATE_SHOW}")`, stranger)).toMatchObject({ __typename: "FeatureDisabled" });
    expect(calls("/shows", "POST")).toHaveLength(0);
    expect(core.requests.filter((request) => request.method !== "GET")).toHaveLength(0);
  });

  it("maps a 400 to InvalidInputError naming the GraphQL field", async () => {
    stack();
    core.routes.set("/shows", () => ({
      status: 400,
      body: { status: 400, detail: "accept the current waiver (v1) to post at a private location", field: "waiver_version" },
    }));
    expect(await mutate(`createShow(input: { name: "x", startsAt: "2030-02-01T21:00:00-06:00", location: { lat: 41.9, lng: -87.7 } })`)).toEqual({
      __typename: "InvalidInputError",
      message: "accept the current waiver (v1) to post at a private location",
      field: "waiverVersion",
    });
  });

  it("is a top-level error when signed out", async () => {
    stack();
    const { body } = await bff.graphql(`mutation { createShow(input: { name: "x", startsAt: "2030-02-01T21:00:00-06:00" }) { __typename } }`);
    expect(body.errors?.[0]?.extensions?.code).toBe("UNAUTHENTICATED");
  });
});

describe("location precision", () => {
  it("passes through the host's exact point and a stranger's approximate one unchanged", async () => {
    stack();
    core.routes.set(`/shows/${PRIVATE_SHOW}`, (request) => ({ status: 200, body: publicShow(PRIVATE_SHOW, viewerFor(request)?.id) }));
    const query = `{ show(id: "${PRIVATE_SHOW}") { location { lat lng } locationPrecision visibility isUserCreated host { handle } } }`;
    expect((await bff.graphql(query, undefined, host)).body.data).toEqual({
      show: { location: EXACT, locationPrecision: "EXACT", visibility: null, isUserCreated: true, host: { handle: "host" } },
    });
    expect((await bff.graphql(query, undefined, stranger)).body.data).toEqual({
      show: { location: PUBLIC_POINT, locationPrecision: "APPROXIMATE", visibility: null, isUserCreated: true, host: { handle: "host" } },
    });
  });
});

describe("updateShow and cancelShow", () => {
  it("updateShow sends the changes, clearing fields given as null", async () => {
    stack();
    core.routes.set(`/shows/${PRIVATE_SHOW}`, () => ({ status: 200, body: hosted(PRIVATE_SHOW, { visibility: "public" }) }));
    const result = await mutate(`updateShow(id: "${PRIVATE_SHOW}", input: { name: "Renamed", genre: null, ticketUrl: null, visibility: PUBLIC, venueId: null })`);
    expect(result).toMatchObject({ __typename: "Show", id: PRIVATE_SHOW, visibility: "PUBLIC", locationPrecision: "EXACT" });
    const [request] = calls(`/shows/${PRIVATE_SHOW}`, "PATCH");
    expect(JSON.parse(request?.body ?? "")).toEqual({ name: "Renamed", visibility: "public", genre: null, ticket_url: null });
    expect(request?.headers["x-audionekt-client"]).toBe("bff");
  });

  it("updateShow maps 404 and 409 to typed errors", async () => {
    stack();
    core.routes.set(`/shows/${PRIVATE_SHOW}`, () => ({ status: 404, body: { status: 404 } }));
    expect(await mutate(`updateShow(id: "${PRIVATE_SHOW}", input: { name: "x" })`)).toEqual({
      __typename: "NotFoundError",
      message: `No show ${PRIVATE_SHOW} hosted by you`,
    });
    core.routes.set(`/shows/${PRIVATE_SHOW}`, () => ({ status: 409, body: { status: 409, detail: "this show is cancelled" } }));
    expect(await mutate(`updateShow(id: "${PRIVATE_SHOW}", input: { name: "x" })`)).toEqual({
      __typename: "ShowCancelledError",
      message: "This show is cancelled",
    });
    expect(await mutate(`updateShow(id: "nope", input: { name: "x" })`)).toMatchObject({ __typename: "NotFoundError" });
  });

  it("cancelShow returns the cancelled show; 404 for someone else's", async () => {
    stack();
    cancelled = true;
    core.routes.set(`/shows/${PRIVATE_SHOW}/cancel`, () => ({ status: 200, body: hosted(PRIVATE_SHOW, { status: "cancelled" }) }));
    expect(await mutate(`cancelShow(id: "${PRIVATE_SHOW}")`)).toMatchObject({ id: PRIVATE_SHOW, status: "CANCELLED" });
    core.routes.set(`/shows/${VENUE_SHOW}/cancel`, () => ({ status: 404, body: { status: 404 } }));
    expect(await mutate(`cancelShow(id: "${VENUE_SHOW}")`)).toMatchObject({ __typename: "NotFoundError" });
  });

  it("keeps unexpected failures top-level", async () => {
    stack();
    core.routes.set(`/shows/${PRIVATE_SHOW}/cancel`, () => ({ status: 500, body: { status: 500 } }));
    const { body } = await bff.graphql(`mutation { cancelShow(id: "${PRIVATE_SHOW}") { __typename } }`, undefined, host);
    expect(body.errors?.[0]?.extensions?.code).toBe("INTERNAL_SERVER_ERROR");
  });
});

describe("Viewer.hostedShows and waiver", () => {
  it("lists the viewer's shows with one batched show lookup", async () => {
    stack();
    core.routes.set("/me/shows", (request) =>
      viewerFor(request)?.diyShows
        ? { status: 200, body: { items: [hosted(PRIVATE_SHOW), hosted(VENUE_SHOW, { visibility: "public" })], next_cursor: "n" } }
        : { status: 404, body: { status: 404 } },
    );
    const query = "{ viewer { hostedShows(first: 2) { nodes { id locationPrecision visibility } pageInfo { endCursor } } } }";
    expect((await bff.graphql(query, undefined, host)).body.data).toEqual({
      viewer: {
        hostedShows: {
          nodes: [
            { id: PRIVATE_SHOW, locationPrecision: "EXACT", visibility: "FRIENDS" },
            { id: VENUE_SHOW, locationPrecision: "EXACT", visibility: "PUBLIC" },
          ],
          pageInfo: { endCursor: "n" },
        },
      },
    });
    expect(calls("/shows", "GET")).toHaveLength(1);
    expect(calls("/me/shows", "GET")[0]?.query.get("limit")).toBe("2");
    // Flag off: empty.
    expect((await bff.graphql(query, undefined, stranger)).body.data).toEqual({
      viewer: { hostedShows: { nodes: [], pageInfo: { endCursor: null } } },
    });
  });

  it("waiver is null unless the flag is on", async () => {
    stack();
    expect((await bff.graphql("{ waiver { version url } }", undefined, host)).body.data).toEqual({
      waiver: { version: "v1", url: "https://example.com/waiver" },
    });
    expect((await bff.graphql("{ waiver { version } }", undefined, stranger)).body.data).toEqual({ waiver: null });
    expect((await bff.graphql("{ waiver { version } }")).body.data).toEqual({ waiver: null });
  });

  it("listed shows are PUBLIC and not user-created", async () => {
    core.routes.set("/shows/tm", () => ({ status: 200, body: { ...publicShow(VENUE_SHOW, undefined), id: "tm", host_user_id: null } }));
    expect((await bff.graphql('{ show(id: "tm") { visibility isUserCreated host { id } } }')).body.data).toEqual({
      show: { visibility: "PUBLIC", isUserCreated: false, host: null },
    });
  });
});
