import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

/** OpenAPI schema map from the generated core API client. */
type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const USER = "00000000-0000-4000-8000-00000000000a";
const OTHER = "00000000-0000-4000-8000-00000000000c";
const ADMIN = "00000000-0000-4000-8000-00000000000b";
const VENUE_1 = "00000000-0000-4000-8000-0000000000b1";
const VENUE_2 = "00000000-0000-4000-8000-0000000000b2";
const SHOW_1 = "00000000-0000-4000-8000-0000000000a1";
const SHOW_2 = "00000000-0000-4000-8000-0000000000a2";
const CLAIM_1 = "00000000-0000-4000-8000-0000000000e1";
const CLAIM_2 = "00000000-0000-4000-8000-0000000000e2";

const user = { cookie: "AUDIONEKT_SESSION=s-user" };
const admin = { cookie: "AUDIONEKT_SESSION=s-admin" };
const POINT = { lat: 41.92, lng: -87.7 };

function venue(id: string, extra: Partial<Schemas["Venue"]> = {}): Schemas["Venue"] {
  return {
    id,
    name: id === VENUE_1 ? "Empty Bottle" : "Sleeping Village",
    location: POINT,
    address: { line1: "1035 N Western Ave", city: "Chicago" },
    url: "https://emptybottle.com",
    description: "Indie rock club",
    sources: [
      {
        source: "osm",
        source_id: "node/1",
        license: "ODbL-1.0",
        attribution: "© OpenStreetMap contributors",
        last_synced_at: "2030-01-01T00:00:00Z",
      },
    ],
    claimed_at: "2030-01-02T00:00:00Z",
    is_managed_by_viewer: false,
    ...extra,
  };
}

function show(id: string, venueId: string, extra: Partial<Schemas["Show"]> = {}): Schemas["Show"] {
  return {
    id,
    name: "Verified Night",
    starts_at: "2030-02-01T21:00:00-06:00",
    local_date: "2030-02-01",
    timezone: "America/Chicago",
    time_tba: false,
    status: "scheduled",
    performers: ["Local Band"],
    venue: { id: venueId, name: venueId === VENUE_1 ? "Empty Bottle" : "Sleeping Village", location: POINT },
    location: POINT,
    location_precision: "exact",
    is_verified_venue_show: false,
    ...extra,
  };
}

function venueClaim(id: string, venueId: string, extra: Partial<Schemas["VenueClaim"]> = {}): Schemas["VenueClaim"] {
  return {
    id,
    venue_id: venueId,
    claimant_id: USER,
    status: "pending",
    evidence: "I book shows at Empty Bottle",
    review_note: null,
    reviewed_at: null,
    created_at: "2030-01-01T12:00:00Z",
    updated_at: "2030-01-01T12:00:00Z",
    ...extra,
  };
}

function profile(id: string, handle: string): Schemas["PublicProfile"] {
  return { id, handle, display_name: handle, roles: [], genres: [], links: [] };
}

function viewerOf(request: RecordedRequest) {
  const session = request.headers.cookie?.split("=")[1];
  return session === "s-user" ? USER : session === "s-admin" ? ADMIN : undefined;
}

beforeAll(async () => {
  const coreApiUrl = await core.start();
  bff = await startBff(testConfig({ coreApiUrl }));
});

afterEach(() => {
  core.requests.length = 0;
  core.routes.clear();
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

describe("Venue fields & Show.isVerifiedVenueShow", () => {
  it("exposes sources, claimedAt, isManagedByViewer, description and isVerifiedVenueShow", async () => {
    core.routes.set(`/venues/${VENUE_1}`, () => ({
      status: 200,
      body: venue(VENUE_1, { is_managed_by_viewer: true }),
    }));
    core.routes.set(`/shows/${SHOW_1}`, () => ({
      status: 200,
      body: show(SHOW_1, VENUE_1, { host_user_id: USER, is_verified_venue_show: true }),
    }));

    const res = await bff.graphql(
      `query ($v: ID!, $s: ID!) {
        venue(id: $v) {
          id description claimedAt isManagedByViewer
          sources { source license attribution }
        }
        show(id: $s) {
          id isUserCreated isVerifiedVenueShow
        }
      }`,
      { v: VENUE_1, s: SHOW_1 },
      user,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      venue: {
        id: VENUE_1,
        description: "Indie rock club",
        claimedAt: "2030-01-02T00:00:00Z",
        isManagedByViewer: true,
        sources: [{ source: "osm", license: "ODbL-1.0", attribution: "© OpenStreetMap contributors" }],
      },
      show: {
        id: SHOW_1,
        isUserCreated: true,
        isVerifiedVenueShow: true,
      },
    });
  });

  it("batches venue lookups when shows select venue sources, claimedAt or isManagedByViewer", async () => {
    core.routes.set("/shows", () => ({
      status: 200,
      body: {
        items: [show(SHOW_1, VENUE_1, { is_verified_venue_show: true }), show(SHOW_2, VENUE_2)],
        next_cursor: null,
      },
    }));
    core.routes.set("/venues", (req) => {
      const ids = req.query.getAll("ids");
      const all = [venue(VENUE_1, { is_managed_by_viewer: true }), venue(VENUE_2, { claimed_at: null })];
      return { status: 200, body: { items: all.filter((v) => ids.includes(v.id)), next_cursor: null } };
    });

    const res = await bff.graphql(
      `{ shows { nodes { id isVerifiedVenueShow venue { id claimedAt isManagedByViewer sources { source } } } } }`,
      undefined,
      user,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      shows: {
        nodes: [
          {
            id: SHOW_1,
            isVerifiedVenueShow: true,
            venue: { id: VENUE_1, claimedAt: "2030-01-02T00:00:00Z", isManagedByViewer: true, sources: [{ source: "osm" }] },
          },
          {
            id: SHOW_2,
            isVerifiedVenueShow: false,
            venue: { id: VENUE_2, claimedAt: null, isManagedByViewer: false, sources: [{ source: "osm" }] },
          },
        ],
      },
    });

    const venueCalls = core.requests.filter((r) => r.path.startsWith("/venues"));
    expect(venueCalls).toHaveLength(1);
    expect(venueCalls[0]?.path).toBe("/venues");
    expect(venueCalls[0]?.query.getAll("ids").sort()).toEqual([VENUE_1, VENUE_2]);
  });
});

describe("claimVenue", () => {
  it("creates a pending venue claim", async () => {
    core.routes.set(`/venues/${VENUE_1}/claims`, (req) => {
      expect(JSON.parse(req.body)).toEqual({ evidence: "I book shows here" });
      return { status: 201, body: venueClaim(CLAIM_1, VENUE_1, { evidence: "I book shows here" }) };
    });
    core.routes.set("/venues", () => ({ status: 200, body: { items: [venue(VENUE_1)], next_cursor: null } }));

    const res = await bff.graphql(
      `mutation ($id: ID!) {
        claimVenue(venueId: $id, evidence: "I book shows here") {
          __typename
          ... on VenueClaim { id status evidence venue { id name } }
        }
      }`,
      { id: VENUE_1 },
      user,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      claimVenue: {
        __typename: "VenueClaim",
        id: CLAIM_1,
        status: "PENDING",
        evidence: "I book shows here",
        venue: { id: VENUE_1, name: "Empty Bottle" },
      },
    });
  });

  it("maps 409 repeat claim to ClaimConflictError, 400 to InvalidInputError, 404/bad id to NotFoundError", async () => {
    core.routes.set(`/venues/${VENUE_1}/claims`, () => ({
      status: 409,
      body: { detail: "You already have an active claim" },
    }));
    core.routes.set(`/venues/${VENUE_2}/claims`, () => ({
      status: 400,
      body: { detail: "evidence is blank", field: "evidence" },
    }));

    const conflict = await bff.graphql(
      `mutation ($id: ID!) { claimVenue(venueId: $id, evidence: "again") { __typename ... on ClaimConflictError { message } } }`,
      { id: VENUE_1 },
      user,
    );
    expect(conflict.body.errors).toBeUndefined();
    expect(conflict.body.data).toEqual({
      claimVenue: { __typename: "ClaimConflictError", message: "You already have an active claim" },
    });

    const invalid = await bff.graphql(
      `mutation ($id: ID!) { claimVenue(venueId: $id, evidence: "") { __typename ... on InvalidInputError { message field } } }`,
      { id: VENUE_2 },
      user,
    );
    expect(invalid.body.data).toEqual({
      claimVenue: { __typename: "InvalidInputError", message: "evidence is blank", field: "evidence" },
    });

    const badId = await bff.graphql(
      `mutation { claimVenue(venueId: "not-a-uuid", evidence: "hi") { __typename ... on NotFoundError { message } } }`,
      undefined,
      user,
    );
    expect(badId.body.data).toEqual({
      claimVenue: { __typename: "NotFoundError", message: "No venue not-a-uuid" },
    });
  });
});

describe("updateVenue", () => {
  it("updates editable fields for a venue manager and clears nulls", async () => {
    core.routes.set(`/venues/${VENUE_1}`, (req) => {
      expect(req.method).toBe("PATCH");
      expect(JSON.parse(req.body)).toEqual({ description: "Updated bio", website: null });
      return { status: 200, body: venue(VENUE_1, { description: "Updated bio", url: null, is_managed_by_viewer: true }) };
    });

    const res = await bff.graphql(
      `mutation ($id: ID!) {
        updateVenue(id: $id, input: { description: "Updated bio", website: null }) {
          __typename
          ... on Venue { id description url isManagedByViewer }
        }
      }`,
      { id: VENUE_1 },
      user,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      updateVenue: {
        __typename: "Venue",
        id: VENUE_1,
        description: "Updated bio",
        url: null,
        isManagedByViewer: true,
      },
    });
  });

  it("maps 403 missing permission to ForbiddenError", async () => {
    core.routes.set(`/venues/${VENUE_1}`, () => ({
      status: 403,
      body: { detail: "You do not manage this venue" },
    }));

    const res = await bff.graphql(
      `mutation ($id: ID!) {
        updateVenue(id: $id, input: { description: "nope" }) {
          __typename
          ... on ForbiddenError { message }
        }
      }`,
      { id: VENUE_1 },
      user,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      updateVenue: { __typename: "ForbiddenError", message: "You do not manage this venue" },
    });
  });
});

describe("ModerationQueue.venueClaims, Viewer.venueClaims & claim review", () => {
  it("batches venue and claimant lookups in moderationQueue.venueClaims", async () => {
    core.routes.set("/venues/claims/pending", (req) => {
      if (viewerOf(req) !== ADMIN) return { status: 403, body: { detail: "Admin only" } };
      return {
        status: 200,
        body: {
          items: [
            venueClaim(CLAIM_1, VENUE_1, { claimant_id: USER }),
            venueClaim(CLAIM_2, VENUE_2, { claimant_id: OTHER }),
          ],
          next_cursor: null,
        },
      };
    });
    core.routes.set("/venues", (req) => {
      const ids = req.query.getAll("ids");
      const all = [venue(VENUE_1), venue(VENUE_2)];
      return { status: 200, body: { items: all.filter((v) => ids.includes(v.id)), next_cursor: null } };
    });
    core.routes.set("/users", (req) => {
      const ids = req.query.getAll("ids");
      const all = [profile(USER, "alice"), profile(OTHER, "bob")];
      return { status: 200, body: { items: all.filter((u) => ids.includes(u.id)) } };
    });

    const res = await bff.graphql(
      `{
        moderationQueue {
          venueClaims {
            nodes {
              id status evidence
              venue { id name }
              claimant { id handle }
            }
          }
        }
      }`,
      undefined,
      admin,
    );

    expect(res.body.errors).toBeUndefined();
    expect(res.body.data).toEqual({
      moderationQueue: {
        venueClaims: {
          nodes: [
            {
              id: CLAIM_1,
              status: "PENDING",
              evidence: "I book shows at Empty Bottle",
              venue: { id: VENUE_1, name: "Empty Bottle" },
              claimant: { id: USER, handle: "alice" },
            },
            {
              id: CLAIM_2,
              status: "PENDING",
              evidence: "I book shows at Empty Bottle",
              venue: { id: VENUE_2, name: "Sleeping Village" },
              claimant: { id: OTHER, handle: "bob" },
            },
          ],
        },
      },
    });

    const venueCalls = core.requests.filter((r) => r.path === "/venues");
    const userCalls = core.requests.filter((r) => r.path === "/users");
    expect(venueCalls).toHaveLength(1);
    expect(userCalls).toHaveLength(1);

    const denied = await bff.graphql(`{ moderationQueue { venueClaims { nodes { id } } } }`, undefined, user);
    expect(denied.body.errors?.[0]?.extensions?.code).toBe("FORBIDDEN");
  });

  it("approves and rejects venue claims and surfaces ReviewConflictError", async () => {
    core.routes.set(`/venues/claims/${CLAIM_1}/approve`, () => ({
      status: 200,
      body: venueClaim(CLAIM_1, VENUE_1, {
        status: "approved",
        review_note: "Welcome",
        reviewed_at: "2030-01-02T00:00:00Z",
      }),
    }));
    core.routes.set(`/venues/claims/${CLAIM_2}/reject`, () => ({
      status: 409,
      body: { detail: "Claim already reviewed" },
    }));

    const approved = await bff.graphql(
      `mutation ($id: ID!) {
        approveVenueClaim(id: $id, note: "Welcome") {
          __typename
          ... on VenueClaim { id status reviewNote reviewedAt }
        }
      }`,
      { id: CLAIM_1 },
      admin,
    );
    expect(approved.body.errors).toBeUndefined();
    expect(approved.body.data).toEqual({
      approveVenueClaim: {
        __typename: "VenueClaim",
        id: CLAIM_1,
        status: "APPROVED",
        reviewNote: "Welcome",
        reviewedAt: "2030-01-02T00:00:00Z",
      },
    });

    const conflict = await bff.graphql(
      `mutation ($id: ID!) {
        rejectVenueClaim(id: $id, note: "Too late") {
          __typename
          ... on ReviewConflictError { message }
        }
      }`,
      { id: CLAIM_2 },
      admin,
    );
    expect(conflict.body.data).toEqual({
      rejectVenueClaim: { __typename: "ReviewConflictError", message: "Claim already reviewed" },
    });
  });

  it("exposes viewer.venueClaims and viewer.features.venueShows and allows createShow when only venue-shows is on", async () => {
    core.routes.set("/me", () => ({
      status: 200,
      body: {
        id: USER,
        handle: "alice",
        display_name: "Alice",
        roles: [],
        genres: [],
        links: [],
        is_admin: false,
        created_at: "2030-01-01T00:00:00Z",
        features: { "diy-shows": false, "venue-shows": true },
      },
    }));
    core.routes.set("/me/venue-claims", () => ({
      status: 200,
      body: { items: [venueClaim(CLAIM_1, VENUE_1, { status: "approved" })], next_cursor: null },
    }));
    core.routes.set("/shows", (req) => {
      if (req.method === "POST") {
        return {
          status: 201,
          body: {
            ...show(SHOW_1, VENUE_1, { host_user_id: USER, is_verified_venue_show: true }),
            visibility: "public",
          },
        };
      }
      return {
        status: 200,
        body: {
          items: [show(SHOW_1, VENUE_1, { host_user_id: USER, is_verified_venue_show: true })],
          next_cursor: null,
        },
      };
    });

    const viewerRes = await bff.graphql(
      `{ viewer { features { diyShows venueShows } venueClaims { nodes { id status } } } }`,
      undefined,
      user,
    );
    expect(viewerRes.body.errors).toBeUndefined();
    expect(viewerRes.body.data).toEqual({
      viewer: {
        features: { diyShows: false, venueShows: true },
        venueClaims: { nodes: [{ id: CLAIM_1, status: "APPROVED" }] },
      },
    });

    const showRes = await bff.graphql(
      `mutation ($v: ID!) {
        createShow(input: { name: "Verified Night", startsAt: "2030-02-01T21:00:00-06:00", venueId: $v }) {
          __typename
          ... on Show { id isVerifiedVenueShow }
        }
      }`,
      { v: VENUE_1 },
      user,
    );
    expect(showRes.body.errors).toBeUndefined();
    expect(showRes.body.data).toEqual({
      createShow: { __typename: "Show", id: SHOW_1, isVerifiedVenueShow: true },
    });
  });
});
