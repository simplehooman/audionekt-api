import type { components } from "./generated/core-api.js";

/** Shorthand for generated OpenAPI component schemas. */
type Schemas = components["schemas"];

/** Core API metro payload (summary or detail) backing the GraphQL `Metro` type. */
export type MetroModel = Schemas["Metro"] | Schemas["MetroDetail"];
/** Core API neighborhood summary backing the GraphQL `Neighborhood` type. */
export type NeighborhoodModel = Schemas["NeighborhoodSummary"];
/** Core API place payload (summary or detail) backing the GraphQL `Place` type. */
export type PlaceModel = Schemas["PlaceSummary"] | Schemas["PlaceDetail"];
/** Core API address object backing the GraphQL `Address` type. */
export type AddressModel = Schemas["Address"];
/** A full venue, or the summary embedded in a show. */
export type VenueModel = Schemas["Venue"] | Schemas["VenueSummary"];
/** Core API show payload backing the GraphQL `Show` type. */
export type ShowModel = Schemas["Show"];
/** `endCursor` may be a thunk, so batched `Venue.shows` only fetches a cursor when it is selected. */
export interface PageInfoModel {
  /** Cursor for the last item in the page, or a lazy loader for it. */
  endCursor: string | null | (() => Promise<string | null>);
  /** Whether another page of results follows this one. */
  hasNextPage: boolean;
}
