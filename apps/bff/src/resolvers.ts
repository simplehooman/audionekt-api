import { GraphQLError } from "graphql";
import type { Resolvers } from "./generated/graphql.js";
import { DateScalar, DateTimeScalar, GeoJSONScalar } from "./scalars.js";

function notImplemented(): never {
  throw new GraphQLError("Not implemented yet", { extensions: { code: "NOT_IMPLEMENTED" } });
}

/** Query resolvers land in P2-8 (places, metros, mapConfig) and P2-9 (venues, shows). */
export const resolvers: Resolvers = {
  DateTime: DateTimeScalar,
  Date: DateScalar,
  GeoJSON: GeoJSONScalar,
  Query: {
    nearestMetro: notImplemented,
    metro: notImplemented,
    places: notImplemented,
    place: notImplemented,
    venues: notImplemented,
    venue: notImplemented,
    shows: notImplemented,
    show: notImplemented,
    mapConfig: notImplemented,
  },
};
