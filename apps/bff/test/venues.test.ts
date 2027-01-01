import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RunningBff } from "./helpers.ts";

type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const V1 = "00000000-0000-4000-8000-000000000001";
const V2 = "00000000-0000-4000-8000-000000000002";
const V3 = "00000000-0000-4000-8000-000000000003";

function venue(id: string, name: string, extra: Partial<Schemas["Venue"]> = {}): Schemas["Venue"] {
  return {
    id,
    name,
    location: { lat: 41.9, lng: -87.7 },
    address: { line1: "1 Test St", city: "Chicago", postal_code: "60601" },
    url: `https://tickets.example/${id}`,
    image_url: null,
    sources: [],
    is_managed_by_viewer: false,
    ...extra,
  };
}

function show(id: string, venueId: string, extra: Partial<Schemas["Show"]> = {}): Schemas["Show"] {
  return {
    id,
    name: `Show ${id}`,
    starts_at: "2030-01-15T20:00:00-06:00",
    local_date: "2030-01-15",
    timezone: "America/Chicago",
    time_tba: false,
    status: "scheduled",
    genre: "Rock",
    sub_genre: null,
    performers: ["Band"],
    ticket_url: null,
    image_url: null,
    venue: { id: venueId, name: `Venue ${venueId.slice(-1)}`, location: { lat: 41.9, lng: -87.7 } },
    location: { lat: 41.9, lng: -87.7 },
    location_precision: "exact",
    is_verified_venue_show: false,
    ...extra,
  };
}

const venues = [venue(V1, "Empty Bottle"), venue(V2, "Hideout"), venue(V3, "Thalia Hall")];
const shows = [show("s1", V1), show("s2", V2), show("s3", V1), show("s4", V1), show("s5", V3)];

/** `/shows` filtered by venue_ids like the core API, one page. */
function showsByVenue(query: URLSearchParams) {
  const ids = query.getAll("venue_ids");
  const items = shows.filter((s) => ids.length === 0 || ids.includes(s.venue?.id ?? "")).slice(0, Number(query.get("limit") ?? 50));
  return { status: 200, body: { items, next_cursor: query.get("limit") === "1" ? "next" : null } satisfies Schemas["PageShow"] };
}

const showRequests = () => core.requests.filter((r) => r.path === "/shows");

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
});

describe("venues with their shows", () => {
  it("batches the default Venue.shows window: exactly two core API calls", async () => {
    core.routes.set("/venues", () => ({ status: 200, body: { items: venues, next_cursor: null } satisfies Schemas["PageVenue"] }));
    core.routes.set("/shows", ({ query }) => showsByVenue(query));
    const response = await bff.graphql("{ venues(first: 50) { nodes { name shows { nodes { name } } } } }");
    expect(response.body).toEqual({
      data: {
        venues: {
          nodes: [
            { name: "Empty Bottle", shows: { nodes: [{ name: "Show s1" }, { name: "Show s3" }, { name: "Show s4" }] } },
            { name: "Hideout", shows: { nodes: [{ name: "Show s2" }] } },
            { name: "Thalia Hall", shows: { nodes: [{ name: "Show s5" }] } },
          ],
        },
      },
    });
    expect(core.requests.map((r) => r.path)).toEqual(["/venues", "/shows"]);
    expect(core.requests[0]?.query.get("limit")).toBe("50");
    const batch = showRequests()[0]?.query;
    expect(batch?.getAll("venue_ids")).toEqual([V1, V2, V3]);
    expect(batch?.get("limit")).toBe("200");
    expect(batch?.has("from")).toBe(false);
    expect(batch?.has("status")).toBe(false);
  });

  it("pages a batched venue's shows, fetching its cursor only when endCursor is selected", async () => {
    core.routes.set("/venues", () => ({ status: 200, body: { items: venues, next_cursor: null } }));
    core.routes.set("/shows", ({ query }) => showsByVenue(query));
    const hasNext = await bff.graphql("{ venues { nodes { shows(first: 1) { nodes { name } pageInfo { hasNextPage } } } } }");
    expect(hasNext.body.data).toEqual({
      venues: {
        nodes: [
          { shows: { nodes: [{ name: "Show s1" }], pageInfo: { hasNextPage: true } } },
          { shows: { nodes: [{ name: "Show s2" }], pageInfo: { hasNextPage: false } } },
          { shows: { nodes: [{ name: "Show s5" }], pageInfo: { hasNextPage: false } } },
        ],
      },
    });
    expect(showRequests()).toHaveLength(1);

    core.requests.length = 0;
    const withCursor = await bff.graphql("{ venues { nodes { shows(first: 1) { pageInfo { endCursor hasNextPage } } } } }");
    expect(withCursor.body.data).toEqual({
      venues: {
        nodes: [
          { shows: { pageInfo: { endCursor: "next", hasNextPage: true } } },
          { shows: { pageInfo: { endCursor: null, hasNextPage: false } } },
          { shows: { pageInfo: { endCursor: null, hasNextPage: false } } },
        ],
      },
    });
    // The batch, plus one call for the only venue with another page.
    expect(showRequests().map((r) => r.query.getAll("venue_ids"))).toEqual([[V1, V2, V3], [V1]]);
  });

  it("fetches Venue.shows per venue when it has arguments, passing window, statuses and after through", async () => {
    core.routes.set("/venues", () => ({ status: 200, body: { items: venues.slice(0, 2), next_cursor: null } }));
    core.routes.set("/shows", ({ query }) => showsByVenue(query));
    const response = await bff.graphql(
      `{ venues { nodes { shows(window: {from: "2030-01-01", to: "2030-01-31T23:59:59-06:00"}, statuses: [CANCELLED, POSTPONED], first: 5, after: "c0") {
          nodes { name } } } } }`,
    );
    expect(response.body.errors).toBeUndefined();
    const calls = showRequests();
    expect(calls.map((r) => r.query.getAll("venue_ids"))).toEqual([[V1], [V2]]);
    for (const call of calls) {
      expect(call.query.get("from")).toBe("2030-01-01");
      expect(call.query.get("to")).toBe("2030-01-31T23:59:59-06:00");
      expect(call.query.getAll("status")).toEqual(["cancelled", "postponed"]);
      expect(call.query.get("limit")).toBe("5");
      expect(call.query.get("cursor")).toBe("c0");
    }
  });

  it("passes venue filters through and maps venue fields", async () => {
    core.routes.set("/venues", () => ({
      status: 200,
      body: { items: [venue(V1, "Empty Bottle", { distance_m: 42, image_url: "https://img.example/v1.jpg" })], next_cursor: "c1" },
    }));
    const response = await bff.graphql(
      `{ venues(area: {near: {point: {lat: 41.9, lng: -87.7}, radiusM: 2000}}, hasUpcomingShows: true, first: 1, after: "c0") {
          nodes { id name url imageUrl distanceM address { line1 postalCode } location { lat } } pageInfo { endCursor hasNextPage } } }`,
    );
    expect(response.body.data).toEqual({
      venues: {
        nodes: [
          {
            id: V1,
            name: "Empty Bottle",
            url: `https://tickets.example/${V1}`,
            imageUrl: "https://img.example/v1.jpg",
            distanceM: 42,
            address: { line1: "1 Test St", postalCode: "60601" },
            location: { lat: 41.9 },
          },
        ],
        pageInfo: { endCursor: "c1", hasNextPage: true },
      },
    });
    expect(Object.fromEntries(core.requests[0]?.query ?? [])).toEqual({
      near: "41.9,-87.7",
      radius_m: "2000",
      has_upcoming_shows: "true",
      limit: "1",
      cursor: "c0",
    });
  });

  it("venue returns a venue, or null when it is missing", async () => {
    core.routes.set(`/venues/${V1}`, () => ({ status: 200, body: venues[0] }));
    const found = await bff.graphql(`{ venue(id: "${V1}") { name } }`);
    expect(found.body).toEqual({ data: { venue: { name: "Empty Bottle" } } });
    const missing = await bff.graphql(`{ venue(id: "${V2}") { name } }`);
    expect(missing.body).toEqual({ data: { venue: null } });
  });
});

describe("shows", () => {
  it("passes area, window, genres, statuses and paging through, and keeps the offset of startsAt", async () => {
    core.routes.set("/shows", () => ({
      status: 200,
      body: {
        items: [show("s1", V1, { time_tba: true, starts_at: "2030-01-15T00:00:00-06:00", status: "rescheduled", distance_m: 12.5, sub_genre: "Indie" })],
        next_cursor: "c2",
      },
    }));
    const response = await bff.graphql(
      `{ shows(area: {bbox: {minLng: -88, minLat: 41, maxLng: -87, maxLat: 42}}, window: {from: "2030-01-15T00:00:00-06:00"},
          genres: ["Rock", "Jazz"], statuses: [RESCHEDULED], first: 10, after: "c1") {
          nodes { id startsAt localDate timezone timeTba status genre subGenre performers distanceM venue { id name } }
          pageInfo { endCursor hasNextPage } } }`,
    );
    expect(response.body.data).toEqual({
      shows: {
        nodes: [
          {
            id: "s1",
            startsAt: "2030-01-15T00:00:00-06:00",
            localDate: "2030-01-15",
            timezone: "America/Chicago",
            timeTba: true,
            status: "RESCHEDULED",
            genre: "Rock",
            subGenre: "Indie",
            performers: ["Band"],
            distanceM: 12.5,
            venue: { id: V1, name: "Venue 1" },
          },
        ],
        pageInfo: { endCursor: "c2", hasNextPage: true },
      },
    });
    const query = core.requests[0]?.query;
    expect(query?.get("bbox")).toBe("-88,41,-87,42");
    expect(query?.get("from")).toBe("2030-01-15T00:00:00-06:00");
    expect(query?.has("to")).toBe(false);
    expect(query?.getAll("genre")).toEqual(["Rock", "Jazz"]);
    expect(query?.getAll("status")).toEqual(["rescheduled"]);
    expect(query?.get("limit")).toBe("10");
    expect(query?.get("cursor")).toBe("c1");
    // Summary fields only: no venue lookup.
    expect(core.requests).toHaveLength(1);
  });

  it("loads full venues for Show.venue in one batched call when more than the summary is selected", async () => {
    core.routes.set("/shows", ({ query }) => showsByVenue(query));
    core.routes.set("/venues", ({ query }) => ({
      status: 200,
      body: { items: venues.filter((v) => query.getAll("ids").includes(v.id)), next_cursor: null },
    }));
    const response = await bff.graphql("{ shows { nodes { id venue { name address { line1 } } } } }");
    expect(response.body.errors).toBeUndefined();
    expect(response.body.data?.shows).toMatchObject({ nodes: expect.arrayContaining([{ id: "s2", venue: { name: "Hideout", address: { line1: "1 Test St" } } }]) });
    const venueCalls = core.requests.filter((r) => r.path === "/venues");
    expect(venueCalls).toHaveLength(1);
    expect(venueCalls[0]?.query.getAll("ids")).toEqual([V1, V2, V3]);
  });

  it("returns an empty page for first: 0 without calling the core API", async () => {
    const response = await bff.graphql("{ shows(first: 0) { nodes { id } } venues(first: 0) { nodes { id } } }");
    expect(response.body.data).toEqual({ shows: { nodes: [] }, venues: { nodes: [] } });
    expect(core.requests).toHaveLength(0);
  });

  it("show returns a show whatever its status, or null when it is missing", async () => {
    core.routes.set("/shows/s1", () => ({ status: 200, body: show("s1", V1, { status: "cancelled" }) }));
    const found = await bff.graphql('{ show(id: "s1") { name status } }');
    expect(found.body).toEqual({ data: { show: { name: "Show s1", status: "CANCELLED" } } });
    const missing = await bff.graphql('{ show(id: "s2") { name } }');
    expect(missing.body).toEqual({ data: { show: null } });
  });

  it("serves user-created shows at private locations with the location the core API decided", async () => {
    const privateShow = show("p1", V1, {
      venue: null,
      host_user_id: "00000000-0000-4000-8000-00000000000a",
      location: { lat: 41.923456, lng: -87.712345 },
      location_precision: "approximate",
    });
    core.routes.set("/shows", () => ({ status: 200, body: { items: [show("s1", V1), privateShow, show("s2", V2)], next_cursor: null } }));
    core.routes.set("/shows/p1", () => ({ status: 200, body: privateShow }));
    core.routes.set("/venues", () => ({ status: 200, body: { items: venues, next_cursor: null } }));

    const listed = await bff.graphql("{ shows { nodes { id venue { id } location { lat lng } locationPrecision isUserCreated } } }");
    expect(listed.body).toEqual({
      data: {
        shows: {
          nodes: [
            { id: "s1", venue: { id: V1 }, location: { lat: 41.9, lng: -87.7 }, locationPrecision: "EXACT", isUserCreated: false },
            { id: "p1", venue: null, location: { lat: 41.923456, lng: -87.712345 }, locationPrecision: "APPROXIMATE", isUserCreated: true },
            { id: "s2", venue: { id: V2 }, location: { lat: 41.9, lng: -87.7 }, locationPrecision: "EXACT", isUserCreated: false },
          ],
        },
      },
    });
    // A venue's shows are the ones at that venue; the private show isn't at one.
    const byVenue = await bff.graphql("{ venues { nodes { id shows { nodes { id } } } } }");
    expect(byVenue.body.errors).toBeUndefined();
    expect(JSON.stringify(byVenue.body)).not.toContain("p1");
    expect((await bff.graphql('{ show(id: "p1") { id venue { id } locationPrecision } }')).body).toEqual({
      data: { show: { id: "p1", venue: null, locationPrecision: "APPROXIMATE" } },
    });
  });
});
