import { GraphQLError } from "graphql";
import { areaQuery } from "./area.js";
import { connection, emptyConnection } from "./connection.js";
import { unwrap, unwrapOrNull } from "./coreApi.js";
import type { PlaceCategory, Resolvers } from "./generated/graphql.js";
import { mapConfig } from "./mapConfig.js";
import type { PlaceModel } from "./models.js";
import { DateScalar, DateTimeScalar, GeoJSONScalar } from "./scalars.js";
import { selects } from "./selection.js";

function notImplemented(): never {
  throw new GraphQLError("Not implemented yet", { extensions: { code: "NOT_IMPLEMENTED" } });
}

/** Venue and show resolvers land in P2-9. */
export const resolvers: Resolvers = {
  DateTime: DateTimeScalar,
  Date: DateScalar,
  GeoJSON: GeoJSONScalar,
  Query: {
    nearestMetro: async (_parent, { point }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/metros/nearest", { params: { query: { lat: point.lat, lng: point.lng } } }), log),
    metro: async (_parent, { slug }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/metros/{slug}", { params: { path: { slug } } }), log),
    places: async (_parent, { area, categories, first, after }, { coreApi, log }) => {
      const limit = first ?? 50;
      if (limit === 0) return emptyConnection<PlaceModel>();
      const query = {
        ...areaQuery(area),
        ...(categories?.length ? { category: categories.map((category) => category.toLowerCase()) } : {}),
        limit,
        ...(after ? { cursor: after } : {}),
      };
      return connection(unwrap(await coreApi.GET("/places", { params: { query } }), log));
    },
    place: async (_parent, { id }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/places/{id}", { params: { path: { id } } }), log),
    venues: notImplemented,
    venue: notImplemented,
    shows: notImplemented,
    show: notImplemented,
    mapConfig: (_parent, _args, { config }) => mapConfig(config),
  },
  Metro: {
    // geometry=true only when the query selects Neighborhood.boundary.
    neighborhoods: async ({ slug }, _args, { coreApi, log }, info) => {
      const geometry = selects(info, "boundary");
      const page = unwrap(
        await coreApi.GET("/metros/{slug}/neighborhoods", { params: { path: { slug }, query: { geometry } } }),
        log,
      );
      return page.items;
    },
  },
  Neighborhood: {
    boundary: ({ geometry }) => geometry ?? null,
  },
  Place: {
    category: ({ category }) => category.toUpperCase() as PlaceCategory,
    distanceM: (place) => ("distance_m" in place ? (place.distance_m ?? null) : null),
  },
  Address: {
    postalCode: ({ postal_code }) => postal_code ?? null,
  },
};
