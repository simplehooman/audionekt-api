import type { components } from "./generated/core-api.js";

type Schemas = components["schemas"];

/** Core API objects the resolvers pass around; field resolvers map them to the GraphQL types. */
export type MetroModel = Schemas["Metro"] | Schemas["MetroDetail"];
export type NeighborhoodModel = Schemas["NeighborhoodSummary"];
export type PlaceModel = Schemas["PlaceSummary"] | Schemas["PlaceDetail"];
export type AddressModel = Schemas["Address"];
/** A full venue, or the summary embedded in a show. */
export type VenueModel = Schemas["Venue"] | Schemas["VenueSummary"];
/**
 * A show at a venue. The core API also returns user-created shows at private locations, with no
 * venue; GraphQL serves those only from P3-13 (#91), so the BFF skips them until then.
 */
export type ShowModel = Schemas["Show"] & { venue: Schemas["VenueSummary"] };

/** Whether [show] is at a venue, so GraphQL can serve it today. */
export function atVenue(show: Schemas["Show"]): show is ShowModel {
  return show.venue != null;
}

/** [page] without the shows GraphQL can't serve yet (see [ShowModel]). */
export function showsAtVenues<P extends { items: Schemas["Show"][] }>(page: P): Omit<P, "items"> & { items: ShowModel[] } {
  return { ...page, items: page.items.filter(atVenue) };
}
/** `endCursor` may be a thunk, so batched `Venue.shows` only fetches a cursor when it is selected. */
export interface PageInfoModel {
  endCursor: string | null | (() => Promise<string | null>);
  hasNextPage: boolean;
}
