import type { components } from "./generated/core-api.js";

type Schemas = components["schemas"];

/** Core API objects the resolvers pass around; field resolvers map them to the GraphQL types. */
export type MetroModel = Schemas["Metro"] | Schemas["MetroDetail"];
export type NeighborhoodModel = Schemas["NeighborhoodSummary"];
export type PlaceModel = Schemas["PlaceSummary"] | Schemas["PlaceDetail"];
export type AddressModel = Schemas["Address"];
/** A full venue, or the summary embedded in a show. */
export type VenueModel = Schemas["Venue"] | Schemas["VenueSummary"];
export type ShowModel = Schemas["Show"];
/** `endCursor` may be a thunk, so batched `Venue.shows` only fetches a cursor when it is selected. */
export interface PageInfoModel {
  endCursor: string | null | (() => Promise<string | null>);
  hasNextPage: boolean;
}
