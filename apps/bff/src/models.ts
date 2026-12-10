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
/** A user's full public profile. */
export type ProfileModel = Schemas["PublicProfile"];
/** A user's public profile, or the summary embedded in friends, requests and blocks. */
export type UserModel = ProfileModel | Schemas["UserSummary"];
export type FriendModel = Schemas["Friend"];
export type FriendRequestModel = Schemas["FriendRequest"];
export type BlockModel = Schemas["BlockedUser"];
/** The signed-in user (`GET /me`). */
export type ViewerModel = Schemas["MeResponse"];
/** `endCursor` may be a thunk, so batched `Venue.shows` only fetches a cursor when it is selected. */
export interface PageInfoModel {
  /** Cursor for the last item in the page, or a lazy loader for it. */
  endCursor: string | null | (() => Promise<string | null>);
  /** Whether another page of results follows this one. */
  hasNextPage: boolean;
}
