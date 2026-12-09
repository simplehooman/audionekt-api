import type { components } from "./generated/core-api.js";

type Schemas = components["schemas"];

/** Core API objects the resolvers pass around; field resolvers map them to the GraphQL types. */
export type MetroModel = Schemas["Metro"] | Schemas["MetroDetail"];
export type NeighborhoodModel = Schemas["NeighborhoodSummary"];
export type PlaceModel = Schemas["PlaceSummary"] | Schemas["PlaceDetail"];
export type AddressModel = Schemas["Address"];
