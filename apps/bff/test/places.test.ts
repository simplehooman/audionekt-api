import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RunningBff } from "./helpers.ts";

type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const chicago: Schemas["MetroDetail"] = {
  id: "00000000-0000-4000-8000-00000000c41c",
  slug: "chicago",
  name: "Chicago",
  timezone: "America/Chicago",
  center: { lat: 41.8781, lng: -87.6298 },
};
const nearest: Omit<Schemas["Metro"], "distance_m"> = {
  slug: chicago.slug,
  name: chicago.name,
  timezone: chicago.timezone,
  center: chicago.center,
};

const osm: Schemas["PlaceSource"] = {
  source: "osm",
  source_id: "node/1",
  license: "ODbL-1.0",
  attribution: "© OpenStreetMap contributors",
  last_synced_at: "2026-12-01T00:00:00Z",
};

function place(id: string, name: string, extra: Partial<Schemas["PlaceSummary"]> = {}): Schemas["PlaceSummary"] {
  return {
    id,
    name,
    category: "record_store",
    location: { lat: 41.92, lng: -87.7 },
    address: { line1: "2856 N Milwaukee Ave", city: "Chicago", state: "IL", postal_code: "60618", country: "US" },
    website: null,
    phone: null,
    sources: [osm],
    ...extra,
  };
}

const neighborhoods: Schemas["NeighborhoodSummary"][] = [
  { slug: "logan-square", name: "Logan Square" },
  { slug: "pilsen", name: "Pilsen" },
];
const square = { type: "MultiPolygon", coordinates: [[[[-87.7, 41.9], [-87.6, 41.9], [-87.6, 42], [-87.7, 41.9]]]] };

const PLACE_FIELDS = "id name category distanceM website address { line1 postalCode } location { lat lng } sources { source license attribution }";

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

describe("metros", () => {
  it("nearestMetro passes the point and maps a miss to null", async () => {
    core.routes.set("/metros/nearest", () => ({ status: 200, body: { ...nearest, distance_m: 120 } satisfies Schemas["Metro"] }));
    const found = await bff.graphql("{ nearestMetro(point: {lat: 41.9, lng: -87.7}) { slug name timezone center { lat lng } } }");
    expect(found.body).toEqual({ data: { nearestMetro: nearest } });
    expect(Object.fromEntries(core.requests[0]?.query ?? [])).toEqual({ lat: "41.9", lng: "-87.7" });

    core.routes.clear();
    const missing = await bff.graphql("{ nearestMetro(point: {lat: 0, lng: 0}) { slug } }");
    expect(missing.body).toEqual({ data: { nearestMetro: null } });
  });

  it("metro looks a metro up by slug, or null", async () => {
    core.routes.set("/metros/chicago", () => ({ status: 200, body: chicago }));
    const found = await bff.graphql('{ metro(slug: "chicago") { slug name } }');
    expect(found.body).toEqual({ data: { metro: { slug: "chicago", name: "Chicago" } } });
    const missing = await bff.graphql('{ metro(slug: "atlantis") { slug } }');
    expect(missing.body).toEqual({ data: { metro: null } });
  });

  it("asks for neighborhood geometry only when boundary is selected", async () => {
    core.routes.set("/metros/chicago", () => ({ status: 200, body: chicago }));
    core.routes.set("/metros/chicago/neighborhoods", ({ query }) => ({
      status: 200,
      body: {
        items: query.get("geometry") === "true" ? neighborhoods.map((n) => ({ ...n, geometry: square as unknown as string })) : neighborhoods,
        next_cursor: null,
      } satisfies Schemas["PageNeighborhoodSummary"],
    }));
    const plain = await bff.graphql('{ metro(slug: "chicago") { neighborhoods { slug name } } }');
    expect(plain.body.data).toEqual({ metro: { neighborhoods } });
    const nearest = core.requests.find((r) => r.path.endsWith("/neighborhoods"));
    expect(nearest?.query.get("geometry")).toBe("false");

    core.requests.length = 0;
    const withBoundary = await bff.graphql(
      '{ metro(slug: "chicago") { neighborhoods { slug ...Shape } } } fragment Shape on Neighborhood { boundary }',
    );
    expect(withBoundary.body.data).toEqual({
      metro: { neighborhoods: [{ slug: "logan-square", boundary: square }, { slug: "pilsen", boundary: square }] },
    });
    expect(core.requests.find((r) => r.path.endsWith("/neighborhoods"))?.query.get("geometry")).toBe("true");
  });
});

describe("places", () => {
  it("maps a neighborhood area and categories, and the place fields", async () => {
    core.routes.set("/places", () => ({
      status: 200,
      body: { items: [place("p1", "Bucket O' Blood")], next_cursor: null } satisfies Schemas["PagePlaceSummary"],
    }));
    const response = await bff.graphql(
      `{ places(area: {neighborhood: {slug: "logan-square"}}, categories: [RECORD_STORE, INSTRUMENT_STORE]) {
          nodes { ${PLACE_FIELDS} } pageInfo { endCursor hasNextPage } } }`,
    );
    expect(response.body).toEqual({
      data: {
        places: {
          nodes: [
            {
              id: "p1",
              name: "Bucket O' Blood",
              category: "RECORD_STORE",
              distanceM: null,
              website: null,
              address: { line1: "2856 N Milwaukee Ave", postalCode: "60618" },
              location: { lat: 41.92, lng: -87.7 },
              sources: [{ source: "osm", license: "ODbL-1.0", attribution: "© OpenStreetMap contributors" }],
            },
          ],
          pageInfo: { endCursor: null, hasNextPage: false },
        },
      },
    });
    const query = core.requests[0]?.query;
    expect(query?.get("neighborhood")).toBe("logan-square");
    expect(query?.has("metro")).toBe(false);
    expect(query?.getAll("category")).toEqual(["record_store", "instrument_store"]);
    expect(query?.get("limit")).toBe("50");
  });

  it.each([
    ["{near: {point: {lat: 41.9, lng: -87.7}, radiusM: 1500}}", { near: "41.9,-87.7", radius_m: "1500" }],
    ["{bbox: {minLng: -87.8, minLat: 41.8, maxLng: -87.6, maxLat: 42}}", { bbox: "-87.8,41.8,-87.6,42" }],
    ['{neighborhood: {slug: "downtown", metro: "chicago"}}', { neighborhood: "downtown", metro: "chicago" }],
    ["null", {}],
  ])("maps area %s to core API parameters", async (area, expected) => {
    core.routes.set("/places", () => ({ status: 200, body: { items: [], next_cursor: null } }));
    const response = await bff.graphql(`{ places(area: ${area}) { nodes { id } } }`);
    expect(response.body.errors).toBeUndefined();
    const query = Object.fromEntries(core.requests[0]?.query ?? []);
    delete query.limit;
    expect(query).toEqual(expected);
  });

  it("rejects an area with more than one kind (@oneOf) without calling the core API", async () => {
    const response = await bff.graphql(
      '{ places(area: {bbox: {minLng: 0, minLat: 0, maxLng: 1, maxLat: 1}, neighborhood: {slug: "x"}}) { nodes { id } } }',
    );
    expect(response.status).toBe(400);
    expect(response.body.errors?.[0]?.message).toMatch(/exactly one key/);
    expect(core.requests).toHaveLength(0);
  });

  it("reports distanceM for near searches and pages with endCursor", async () => {
    core.routes.set("/places", ({ query }) =>
      query.get("cursor") === "c1"
        ? { status: 200, body: { items: [place("p3", "C", { distance_m: 300 })], next_cursor: null } }
        : {
            status: 200,
            body: { items: [place("p1", "A", { distance_m: 100 }), place("p2", "B", { distance_m: 200 })], next_cursor: "c1" },
          },
    );
    const page = (after: string) =>
      bff.graphql(
        `query($after: String) { places(area: {near: {point: {lat: 41.9, lng: -87.7}, radiusM: 1000}}, first: 2, after: $after) {
            nodes { id distanceM } pageInfo { endCursor hasNextPage } } }`,
        { after },
      );
    const first = await page("");
    expect(first.body.data).toEqual({
      places: { nodes: [{ id: "p1", distanceM: 100 }, { id: "p2", distanceM: 200 }], pageInfo: { endCursor: "c1", hasNextPage: true } },
    });
    expect(core.requests[0]?.query.get("limit")).toBe("2");
    expect(core.requests[0]?.query.has("cursor")).toBe(false);
    const second = await page("c1");
    expect(second.body.data).toEqual({
      places: { nodes: [{ id: "p3", distanceM: 300 }], pageInfo: { endCursor: null, hasNextPage: false } },
    });
    expect(core.requests[1]?.query.get("cursor")).toBe("c1");
  });

  it("returns an empty page for first: 0 without calling the core API", async () => {
    const response = await bff.graphql("{ places(first: 0) { nodes { id } pageInfo { endCursor hasNextPage } } }");
    expect(response.body.data).toEqual({ places: { nodes: [], pageInfo: { endCursor: null, hasNextPage: false } } });
    expect(core.requests).toHaveLength(0);
  });

  it("maps core API 400s on places to BAD_USER_INPUT", async () => {
    core.routes.set("/places", () => ({
      status: 400,
      contentType: "application/problem+json",
      body: { status: 400, title: "Bad Request", detail: "radius_m must be from 1 to 50000", parameter: "radius_m" },
    }));
    const response = await bff.graphql("{ places(area: {near: {point: {lat: 41.9, lng: -87.7}, radiusM: 0}}) { nodes { id } } }");
    expect(response.body.errors?.[0]).toMatchObject({
      message: "radius_m must be from 1 to 50000",
      extensions: { code: "BAD_USER_INPUT", parameter: "radius_m" },
    });
  });

  it("place returns one place with its sources, or null", async () => {
    const detail: Schemas["PlaceDetail"] = { ...place("p1", "Bucket O' Blood"), metro: "chicago" };
    core.routes.set("/places/p1", () => ({ status: 200, body: detail }));
    const found = await bff.graphql('{ place(id: "p1") { id category distanceM sources { source } } }');
    expect(found.body).toEqual({ data: { place: { id: "p1", category: "RECORD_STORE", distanceM: null, sources: [{ source: "osm" }] } } });
    const missing = await bff.graphql('{ place(id: "p2") { id } }');
    expect(missing.body).toEqual({ data: { place: null } });
  });
});

describe("mapConfig", () => {
  const QUERY = "{ mapConfig { basemap { id tileJsonUrl minZoom maxZoom attribution } layers { id tileJsonUrl minZoom maxZoom attribution } } }";
  const layers = [
    { id: "venues", tileJsonUrl: "http://localhost:3001/venues", minZoom: 10, maxZoom: 16, attribution: "© OpenStreetMap contributors, Overture Maps Foundation" },
    { id: "places", tileJsonUrl: "http://localhost:3001/places", minZoom: 10, maxZoom: 16, attribution: "© OpenStreetMap contributors, Overture Maps Foundation" },
    { id: "neighborhoods", tileJsonUrl: "http://localhost:3001/neighborhoods", minZoom: 8, maxZoom: 16, attribution: "City of Chicago" },
  ];

  it("lists Martin's data sources and no basemap by default, without calling the core API", async () => {
    const response = await bff.graphql(QUERY);
    expect(response.body).toEqual({ data: { mapConfig: { basemap: null, layers } } });
    expect(core.requests).toHaveLength(0);
  });

  it("adds the basemap when MARTIN_BASEMAP is on", async () => {
    const withBasemap = await startBff(testConfig({ martinPublicUrl: "https://tiles.example", martinBasemap: true }));
    try {
      const response = await withBasemap.graphql(QUERY);
      expect(response.body.data?.mapConfig).toMatchObject({
        basemap: { id: "basemap", tileJsonUrl: "https://tiles.example/basemap", minZoom: 0, maxZoom: 15, attribution: "Protomaps, © OpenStreetMap contributors" },
        layers: layers.map((layer) => ({ ...layer, tileJsonUrl: layer.tileJsonUrl.replace("http://localhost:3001", "https://tiles.example") })),
      });
    } finally {
      await withBasemap.bff.stop();
    }
  });
});
