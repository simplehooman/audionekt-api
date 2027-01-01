import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const USER = "00000000-0000-4000-8000-00000000000a";
const ADMIN = "00000000-0000-4000-8000-00000000000b";
const SHOW = "00000000-0000-4000-8000-0000000000a1";
const VENUE = "00000000-0000-4000-8000-0000000000b1";
const PLACE = "00000000-0000-4000-8000-0000000000c1";
const GONE = "00000000-0000-4000-8000-0000000000c9";
const SUBMISSION = "00000000-0000-4000-8000-0000000000d1";
const CLAIM = "00000000-0000-4000-8000-0000000000e1";

const user = { cookie: "AUDIONEKT_SESSION=s-user" };
const admin = { cookie: "AUDIONEKT_SESSION=s-admin" };
const POINT = { lat: 41.92, lng: -87.7 };

const placeId = (n: number) => `00000000-0000-4000-8000-${n.toString(16).padStart(12, "0")}`;

function viewerOf(request: RecordedRequest) {
  const session = request.headers.cookie?.split("=")[1];
  return session === "s-user" ? USER : session === "s-admin" ? ADMIN : undefined;
}

function place(id: string, name = "Shuga Records"): Schemas["PlaceSummary"] {
  return {
    id,
    name,
    category: "record_store",
    location: POINT,
    address: { line1: "1272 N Milwaukee Ave", city: "Chicago" },
    website: null,
    phone: null,
    sources: [],
  };
}

function placeDetail(id: string, extra: Partial<Schemas["PlaceDetail"]> = {}): Schemas["PlaceDetail"] {
  return { ...place(id), metro: "chicago", description: "Vinyl", claimed_at: "2030-01-02T00:00:00Z", ...extra };
}

const venue: Schemas["Venue"] = {
  id: VENUE,
  name: "Empty Bottle",
  location: POINT,
  address: { city: "Chicago" },
  sources: [],
  is_managed_by_viewer: false,
};

const show: Schemas["Show"] = {
  id: SHOW,
  name: "Night",
  starts_at: "2030-02-01T21:00:00-06:00",
  local_date: "2030-02-01",
  timezone: "America/Chicago",
  time_tba: false,
  status: "scheduled",
  performers: [],
  venue: { id: VENUE, name: "Empty Bottle", location: POINT },
  location: POINT,
  location_precision: "exact",
  is_verified_venue_show: false,
};

function submission(extra: Partial<Schemas["PlaceSubmission"]> = {}): Schemas["PlaceSubmission"] {
  return {
    id: SUBMISSION,
    status: "pending",
    name: "Shuga Records",
    category: "record_store",
    address: { line1: "1272 N Milwaukee Ave" },
    location: POINT,
    metro: "chicago",
    submitter_id: USER,
    created_at: "2030-01-01T00:00:00Z",
    ...extra,
  };
}

function claim(extra: Partial<Schemas["PlaceClaim"]> = {}): Schemas["PlaceClaim"] {
  return {
    id: CLAIM,
    status: "pending",
    place_id: PLACE,
    place_name: "Shuga Records",
    claimant_id: USER,
    evidence: "I own it",
    created_at: "2030-01-01T00:00:00Z",
    ...extra,
  };
}

const problem = (status: number, detail: string, extra: Record<string, unknown> = {}) => ({
  status,
  contentType: "application/problem+json",
  body: { status, detail, ...extra },
});

/** What the viewer saved, by core type; mutated by PUT/DELETE. */
let saved: { type: "show" | "venue" | "place"; id: string; saved_at: string }[] = [];

function stack() {
  core.routes.set("/users", (request) => ({
    status: 200,
    body: {
      items: request.query.getAll("ids").map((id) => ({
        id,
        handle: id === ADMIN ? "admin" : "user",
        display_name: "Someone",
        avatar_url: null,
        bio: null,
        roles: [],
        genres: [],
        links: [],
      })),
    },
  }));
  core.routes.set("/places", (request) => ({
    status: 200,
    body: { items: request.query.has("ids") ? request.query.getAll("ids").filter((id) => id !== GONE).map((id) => place(id)) : [] },
  }));
  core.routes.set("/venues", (request) => ({ status: 200, body: { items: request.query.getAll("ids").includes(VENUE) ? [venue] : [] } }));
  core.routes.set("/shows", (request) => ({ status: 200, body: { items: request.query.getAll("ids").includes(SHOW) ? [show] : [] } }));
  core.routes.set("/me/saved", (request) => {
    if (!viewerOf(request)) return { status: 401, body: { status: 401 } };
    const type = request.query.get("type");
    const ids = request.query.getAll("ids");
    const items = saved.filter((item) => (!type || item.type === type) && (ids.length === 0 || ids.includes(item.id)));
    return { status: 200, body: { items, next_cursor: null } };
  });
  for (const [type, id] of [
    ["show", SHOW],
    ["venue", VENUE],
    ["place", PLACE],
  ] as const) {
    core.routes.set(`/me/saved/${type}/${id}`, (request) => {
      saved = saved.filter((item) => !(item.type === type && item.id === id));
      if (request.method === "PUT") saved.unshift({ type, id, saved_at: "2030-01-05T00:00:00Z" });
      return { status: 204 };
    });
  }
}

const calls = (path: string, method = "GET") => core.requests.filter((request) => request.path === path && request.method === method);

async function query(document: string, session: Record<string, string> = user) {
  const { body } = await bff.graphql(document, undefined, session);
  return body;
}

async function mutate(document: string, session: Record<string, string> = user) {
  const body = await query(`mutation { result: ${document} }`, session);
  expect(body.errors).toBeUndefined();
  return body.data?.result as Record<string, unknown>;
}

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
  saved = [];
});

describe("isSaved", () => {
  it("answers 50 places with one saved-items call", async () => {
    stack();
    const ids = Array.from({ length: 50 }, (_, i) => placeId(i + 1));
    saved = [ids[3], ids[17]].map((id) => ({ type: "place" as const, id: id!, saved_at: "2030-01-01T00:00:00Z" }));
    core.routes.set("/places", () => ({ status: 200, body: { items: ids.map((id) => place(id)) } }));
    const body = await query("{ places(first: 50) { nodes { id isSaved } } }");
    expect(body.errors).toBeUndefined();
    const nodes = (body.data?.places as { nodes: { id: string; isSaved: boolean }[] }).nodes;
    expect(nodes.filter((node) => node.isSaved).map((node) => node.id)).toEqual([ids[3], ids[17]]);
    expect(calls("/me/saved")).toHaveLength(1);
    expect(calls("/me/saved")[0]?.query.get("type")).toBe("place");
    expect(calls("/me/saved")[0]?.query.getAll("ids")).toEqual(ids);
    expect(calls("/me/saved")[0]?.query.has("limit")).toBe(false);
  });

  it("asks only about the items being resolved, not every saved item", async () => {
    stack();
    saved = [PLACE, placeId(99)].map((id) => ({ type: "place" as const, id, saved_at: "2030-01-01T00:00:00Z" }));
    core.routes.set(`/places/${PLACE}`, () => ({ status: 200, body: placeDetail(PLACE) }));
    const body = await query(`{ place(id: "${PLACE}") { isSaved } }`);
    expect(body.data).toEqual({ place: { isSaved: true } });
    expect(calls("/me/saved")).toHaveLength(1);
    expect(calls("/me/saved")[0]?.query.getAll("ids")).toEqual([PLACE]);
  });

  it("is one call per type across shows, venues and places", async () => {
    stack();
    saved = [{ type: "venue", id: VENUE, saved_at: "2030-01-01T00:00:00Z" }];
    core.routes.set(`/venues/${VENUE}`, () => ({ status: 200, body: venue }));
    core.routes.set(`/shows/${SHOW}`, () => ({ status: 200, body: show }));
    const body = await query(`{ venue(id: "${VENUE}") { isSaved } show(id: "${SHOW}") { isSaved venue { isSaved } } }`);
    expect(body.data).toEqual({ venue: { isSaved: true }, show: { isSaved: false, venue: { isSaved: true } } });
    expect(calls("/me/saved").map((request) => request.query.get("type")).sort()).toEqual(["show", "venue"]);
  });

  it("is false when signed out", async () => {
    stack();
    core.routes.set(`/places/${PLACE}`, () => ({ status: 200, body: placeDetail(PLACE) }));
    const body = await query(`{ place(id: "${PLACE}") { isSaved } }`, {});
    expect(body).toEqual({ data: { place: { isSaved: false } } });
  });
});

describe("viewer.saved", () => {
  it("fills items in with the batched loaders and leaves out ones that are gone", async () => {
    stack();
    core.routes.set("/me", () => ({ status: 200, body: { id: USER } }));
    saved = [
      { type: "show", id: SHOW, saved_at: "2030-01-04T00:00:00Z" },
      { type: "venue", id: VENUE, saved_at: "2030-01-03T00:00:00Z" },
      { type: "place", id: PLACE, saved_at: "2030-01-02T00:00:00Z" },
      { type: "place", id: GONE, saved_at: "2030-01-01T00:00:00Z" },
    ];
    const body = await query(`{ viewer { saved(first: 10) {
      nodes { savedAt item { __typename ... on Show { id name } ... on Venue { id name } ... on Place { id name isSaved } } }
      pageInfo { hasNextPage }
    } } }`);
    expect(body.errors).toBeUndefined();
    expect(body.data).toEqual({
      viewer: {
        saved: {
          nodes: [
            { savedAt: "2030-01-04T00:00:00Z", item: { __typename: "Show", id: SHOW, name: "Night" } },
            { savedAt: "2030-01-03T00:00:00Z", item: { __typename: "Venue", id: VENUE, name: "Empty Bottle" } },
            { savedAt: "2030-01-02T00:00:00Z", item: { __typename: "Place", id: PLACE, name: "Shuga Records", isSaved: true } },
          ],
          pageInfo: { hasNextPage: false },
        },
      },
    });
    expect(calls("/places")).toHaveLength(1);
    expect(calls("/places")[0]?.query.getAll("ids")).toEqual([PLACE, GONE]);
    expect(calls("/venues")).toHaveLength(1);
    expect(calls("/shows")).toHaveLength(1);
  });

  it("filters by type", async () => {
    stack();
    core.routes.set("/me", () => ({ status: 200, body: { id: USER } }));
    await query("{ viewer { saved(type: VENUE, first: 5, after: \"c1\") { nodes { savedAt } } } }");
    const request = calls("/me/saved")[0];
    expect([request?.query.get("type"), request?.query.get("limit"), request?.query.get("cursor")]).toEqual(["venue", "5", "c1"]);
  });
});

describe("save and unsave", () => {
  it("saves an item and returns it with its new state", async () => {
    stack();
    const result = await mutate(`save(type: PLACE, id: "${PLACE}") { __typename ... on Place { id isSaved } }`);
    expect(result).toEqual({ __typename: "Place", id: PLACE, isSaved: true });
    const put = calls(`/me/saved/place/${PLACE}`, "PUT")[0];
    expect(put?.headers["x-audionekt-client"]).toBe("bff");
  });

  it("unsaves a show", async () => {
    stack();
    saved = [{ type: "show", id: SHOW, saved_at: "2030-01-01T00:00:00Z" }];
    const result = await mutate(`unsave(type: SHOW, id: "${SHOW}") { __typename ... on Show { id isSaved } }`);
    expect(result).toEqual({ __typename: "Show", id: SHOW, isSaved: false });
    expect(calls(`/me/saved/show/${SHOW}`, "DELETE")).toHaveLength(1);
  });

  it("is NotFoundError for an item the viewer can't see, or a malformed id", async () => {
    stack();
    const missing = await mutate(`save(type: VENUE, id: "${GONE}") { __typename ... on UserError { message } }`);
    expect(missing.__typename).toBe("NotFoundError");
    const malformed = await mutate(`save(type: VENUE, id: "nope") { __typename }`);
    expect(malformed).toEqual({ __typename: "NotFoundError" });
    expect(core.requests.filter((request) => request.path.includes("nope"))).toHaveLength(0);
  });

  it("is UNAUTHENTICATED when signed out", async () => {
    stack();
    core.routes.set(`/me/saved/place/${PLACE}`, () => ({ status: 401, body: { status: 401 } }));
    const body = await query(`mutation { save(type: PLACE, id: "${PLACE}") { __typename } }`, {});
    expect(body.errors?.[0]?.extensions?.code).toBe("UNAUTHENTICATED");
  });
});

const SUBMISSION_FIELDS = `__typename
  ... on PlaceSubmission { id status name category metro address { line1 } place { id } submitter { handle } reviewNote }
  ... on UserError { message }
  ... on InvalidInputError { field }
  ... on DuplicatePlaceError { existingPlace { id name } }`;

describe("submitPlace", () => {
  const input = `{ name: "Shuga Records", category: RECORD_STORE, location: { lat: 41.92, lng: -87.7 },
    address: { line1: "1272 N Milwaukee Ave", postalCode: "60622" }, website: "https://shuga.example", commercialOrPublic: true }`;

  it("submits a place", async () => {
    stack();
    core.routes.set("/places/submissions", () => ({ status: 201, body: submission() }));
    const result = await mutate(`submitPlace(input: ${input}) { ${SUBMISSION_FIELDS} }`);
    expect(result).toEqual({
      __typename: "PlaceSubmission",
      id: SUBMISSION,
      status: "PENDING",
      name: "Shuga Records",
      category: "RECORD_STORE",
      metro: "chicago",
      address: { line1: "1272 N Milwaukee Ave" },
      place: null,
      submitter: { handle: "user" },
      reviewNote: null,
    });
    const request = calls("/places/submissions", "POST")[0];
    expect(request?.headers["x-audionekt-client"]).toBe("bff");
    expect(JSON.parse(request?.body ?? "")).toEqual({
      name: "Shuga Records",
      category: "record_store",
      location: POINT,
      commercial_or_public: true,
      description: null,
      website: "https://shuga.example",
      phone: null,
      address: { line1: "1272 N Milwaukee Ave", line2: null, city: null, state: null, postal_code: "60622", country: null },
    });
  });

  it("is DuplicatePlaceError, with the existing place, for a likely duplicate", async () => {
    stack();
    core.routes.set("/places/submissions", () =>
      problem(409, "this looks like a place that's already on the map", { existing_place_id: PLACE }),
    );
    const result = await mutate(`submitPlace(input: ${input}) { ${SUBMISSION_FIELDS} }`);
    expect(result).toEqual({
      __typename: "DuplicatePlaceError",
      message: "this looks like a place that's already on the map",
      existingPlace: { id: PLACE, name: "Shuga Records" },
    });
  });

  it("is InvalidInputError naming the field", async () => {
    stack();
    core.routes.set("/places/submissions", () => problem(400, "confirm this is a commercial or public location", { field: "commercial_or_public" }));
    const result = await mutate(`submitPlace(input: ${input}) { ${SUBMISSION_FIELDS} }`);
    expect(result).toMatchObject({ __typename: "InvalidInputError", field: "commercialOrPublic" });
  });
});

const CLAIM_FIELDS = `__typename
  ... on PlaceClaim { id status place { id } placeName claimant { handle } evidence reviewNote }
  ... on UserError { message }
  ... on InvalidInputError { field }`;

describe("claimPlace", () => {
  it("claims a place", async () => {
    stack();
    core.routes.set(`/places/${PLACE}/claims`, () => ({ status: 201, body: claim() }));
    const result = await mutate(`claimPlace(placeId: "${PLACE}", evidence: "I own it") { ${CLAIM_FIELDS} }`);
    expect(result).toEqual({
      __typename: "PlaceClaim",
      id: CLAIM,
      status: "PENDING",
      place: { id: PLACE },
      placeName: "Shuga Records",
      claimant: { handle: "user" },
      evidence: "I own it",
      reviewNote: null,
    });
    expect(JSON.parse(calls(`/places/${PLACE}/claims`, "POST")[0]?.body ?? "")).toEqual({ evidence: "I own it" });
  });

  it("is ClaimConflictError for a repeat claim", async () => {
    stack();
    core.routes.set(`/places/${PLACE}/claims`, () => problem(409, `you already have a pending claim on place ${PLACE}`));
    const result = await mutate(`claimPlace(placeId: "${PLACE}", evidence: "again") { ${CLAIM_FIELDS} }`);
    expect(result).toEqual({ __typename: "ClaimConflictError", message: `you already have a pending claim on place ${PLACE}` });
  });

  it("is NotFoundError for an unknown place and InvalidInputError for missing evidence", async () => {
    stack();
    core.routes.set(`/places/${PLACE}/claims`, () => problem(400, "evidence is required", { field: "evidence" }));
    expect(await mutate(`claimPlace(placeId: "${GONE}", evidence: "x") { ${CLAIM_FIELDS} }`)).toMatchObject({ __typename: "NotFoundError" });
    expect(await mutate(`claimPlace(placeId: "${PLACE}", evidence: " ") { ${CLAIM_FIELDS} }`)).toMatchObject({
      __typename: "InvalidInputError",
      field: "evidence",
    });
  });
});

describe("updatePlace", () => {
  const PLACE_RESULT = "__typename ... on Place { id description claimedAt website } ... on UserError { message } ... on InvalidInputError { field }";

  it("sends only the given fields, null clearing, and returns the place without another lookup", async () => {
    stack();
    core.routes.set(`/places/${PLACE}`, () => ({ status: 200, body: placeDetail(PLACE, { description: "Records", website: null }) }));
    const result = await mutate(`updatePlace(id: "${PLACE}", input: { description: "Records", website: null }) { ${PLACE_RESULT} }`);
    expect(result).toEqual({ __typename: "Place", id: PLACE, description: "Records", claimedAt: "2030-01-02T00:00:00Z", website: null });
    const patches = calls(`/places/${PLACE}`, "PATCH");
    expect(patches).toHaveLength(1);
    expect(JSON.parse(patches[0]?.body ?? "")).toEqual({ description: "Records", website: null });
    expect(calls(`/places/${PLACE}`, "GET")).toHaveLength(0);
  });

  it("is a top-level FORBIDDEN for someone who doesn't manage the place", async () => {
    stack();
    core.routes.set(`/places/${PLACE}`, () => problem(403, "only this place's managers can edit it"));
    const body = await query(`mutation { updatePlace(id: "${PLACE}", input: { phone: "555" }) { __typename } }`);
    expect(body.errors?.[0]?.extensions?.code).toBe("FORBIDDEN");
  });

  it("is InvalidInputError for a bad website and NotFoundError for an unknown place", async () => {
    stack();
    core.routes.set(`/places/${PLACE}`, () => problem(400, "website must be an https URL", { field: "website" }));
    expect(await mutate(`updatePlace(id: "${PLACE}", input: { website: "http://x" }) { ${PLACE_RESULT} }`)).toMatchObject({
      __typename: "InvalidInputError",
      field: "website",
    });
    expect(await mutate(`updatePlace(id: "${GONE}", input: { phone: "1" }) { ${PLACE_RESULT} }`)).toMatchObject({ __typename: "NotFoundError" });
  });
});

describe("Place.description and claimedAt", () => {
  it("come from the list rows, with no per-place detail lookup", async () => {
    stack();
    const row = { ...place(PLACE), description: "Vinyl", claimed_at: "2030-01-02T00:00:00Z" };
    core.routes.set("/places", () => ({ status: 200, body: { items: [row, place(GONE)] } }));
    const body = await query("{ places { nodes { description claimedAt } } }");
    expect(body.data).toEqual({
      places: { nodes: [{ description: "Vinyl", claimedAt: "2030-01-02T00:00:00Z" }, { description: null, claimedAt: null }] },
    });
    expect(core.requests.filter((request) => request.path.startsWith("/places/"))).toEqual([]);
  });
});

describe("viewer.submissions and viewer.claims", () => {
  it("lists the viewer's own", async () => {
    stack();
    core.routes.set("/me", () => ({ status: 200, body: { id: USER } }));
    core.routes.set("/me/submissions", () => ({ status: 200, body: { items: [submission({ status: "approved", place_id: PLACE })], next_cursor: "n" } }));
    core.routes.set("/me/claims", () => ({ status: 200, body: { items: [claim({ status: "rejected", review_note: "No proof" })] } }));
    const body = await query(`{ viewer {
      submissions(first: 1) { nodes { status place { id } } pageInfo { endCursor hasNextPage } }
      claims { nodes { status reviewNote } }
    } }`);
    expect(body.data).toEqual({
      viewer: {
        submissions: { nodes: [{ status: "APPROVED", place: { id: PLACE } }], pageInfo: { endCursor: "n", hasNextPage: true } },
        claims: { nodes: [{ status: "REJECTED", reviewNote: "No proof" }] },
      },
    });
    expect(calls("/me/submissions")[0]?.query.get("limit")).toBe("1");
  });
});

describe("moderation", () => {
  function adminOnly(body: unknown) {
    return (request: RecordedRequest) => (viewerOf(request) === ADMIN ? { status: 200, body } : problem(403, "admins only"));
  }

  it("lists pending submissions and claims for admins", async () => {
    stack();
    core.routes.set("/places/submissions/pending", adminOnly({ items: [submission()] }));
    core.routes.set("/places/claims/pending", adminOnly({ items: [claim()] }));
    const body = await query(
      "{ moderationQueue { submissions { nodes { id submitter { handle } } } claims { nodes { id claimant { handle } } } } }",
      admin,
    );
    expect(body.data).toEqual({
      moderationQueue: {
        submissions: { nodes: [{ id: SUBMISSION, submitter: { handle: "user" } }] },
        claims: { nodes: [{ id: CLAIM, claimant: { handle: "user" } }] },
      },
    });
  });

  it("is FORBIDDEN for non-admins, as the core API decides", async () => {
    stack();
    core.routes.set("/places/submissions/pending", adminOnly({ items: [] }));
    core.routes.set(`/places/submissions/${SUBMISSION}/approve`, () => problem(403, "admins only"));
    const list = await query("{ moderationQueue { submissions { nodes { id } } } }");
    expect(list.errors?.[0]?.extensions?.code).toBe("FORBIDDEN");
    const approve = await query(`mutation { approveSubmission(id: "${SUBMISSION}") { __typename } }`);
    expect(approve.errors?.[0]?.extensions?.code).toBe("FORBIDDEN");
  });

  it("approves a submission, which links the new place", async () => {
    stack();
    core.routes.set(`/places/submissions/${SUBMISSION}/approve`, () => ({
      status: 200,
      body: submission({ status: "approved", place_id: PLACE }),
    }));
    const result = await mutate(`approveSubmission(id: "${SUBMISSION}") { ${SUBMISSION_FIELDS} }`, admin);
    expect(result).toMatchObject({ __typename: "PlaceSubmission", status: "APPROVED", place: { id: PLACE } });
    const request = calls(`/places/submissions/${SUBMISSION}/approve`, "POST")[0];
    expect(request?.headers["x-audionekt-client"]).toBe("bff");
    expect(JSON.parse(request?.body ?? "")).toEqual({});
  });

  it("rejects a submission with a note", async () => {
    stack();
    core.routes.set(`/places/submissions/${SUBMISSION}/reject`, () => ({
      status: 200,
      body: submission({ status: "rejected", review_note: "It's a house" }),
    }));
    const result = await mutate(`rejectSubmission(id: "${SUBMISSION}", note: "It's a house") { ${SUBMISSION_FIELDS} }`, admin);
    expect(result).toMatchObject({ status: "REJECTED", reviewNote: "It's a house" });
    expect(JSON.parse(calls(`/places/submissions/${SUBMISSION}/reject`, "POST")[0]?.body ?? "")).toEqual({ note: "It's a house" });
  });

  it("tells a duplicate from an already reviewed submission", async () => {
    stack();
    core.routes.set(`/places/submissions/${SUBMISSION}/approve`, () =>
      problem(409, "this looks like a place that's already on the map", { existing_place_id: PLACE }),
    );
    expect(await mutate(`approveSubmission(id: "${SUBMISSION}") { ${SUBMISSION_FIELDS} }`, admin)).toMatchObject({
      __typename: "DuplicatePlaceError",
      existingPlace: { id: PLACE },
    });
    core.routes.set(`/places/submissions/${SUBMISSION}/approve`, () => problem(409, `submission ${SUBMISSION} is already approved`));
    expect(await mutate(`approveSubmission(id: "${SUBMISSION}") { ${SUBMISSION_FIELDS} }`, admin)).toEqual({
      __typename: "ReviewConflictError",
      message: `submission ${SUBMISSION} is already approved`,
    });
  });

  it("is NotFoundError for an unknown or malformed submission", async () => {
    stack();
    expect(await mutate(`approveSubmission(id: "${GONE}") { __typename }`, admin)).toEqual({ __typename: "NotFoundError" });
    expect(await mutate(`rejectSubmission(id: "x", note: "n") { __typename }`, admin)).toEqual({ __typename: "NotFoundError" });
  });

  it("approves and rejects claims", async () => {
    stack();
    core.routes.set(`/places/claims/${CLAIM}/approve`, () => ({ status: 200, body: claim({ status: "approved" }) }));
    core.routes.set(`/places/claims/${CLAIM}/reject`, () => problem(409, `claim ${CLAIM} is already approved`));
    expect(await mutate(`approveClaim(id: "${CLAIM}", note: "ok") { ${CLAIM_FIELDS} }`, admin)).toMatchObject({
      __typename: "PlaceClaim",
      status: "APPROVED",
    });
    expect(JSON.parse(calls(`/places/claims/${CLAIM}/approve`, "POST")[0]?.body ?? "")).toEqual({ note: "ok" });
    expect(await mutate(`rejectClaim(id: "${CLAIM}", note: "late") { ${CLAIM_FIELDS} }`, admin)).toEqual({
      __typename: "ReviewConflictError",
      message: `claim ${CLAIM} is already approved`,
    });
  });

  it("is InvalidInputError when the core API rejects the note", async () => {
    stack();
    core.routes.set(`/places/claims/${CLAIM}/reject`, () => problem(400, "a note is required to reject", { field: "note" }));
    expect(await mutate(`rejectClaim(id: "${CLAIM}", note: " ") { ${CLAIM_FIELDS} }`, admin)).toMatchObject({
      __typename: "InvalidInputError",
      field: "note",
    });
  });
});
