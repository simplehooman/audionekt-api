import type { components } from "./generated/core-api.ts";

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
 * A show as the core API serves it to the viewer: at a venue, or user-created at a private location
 * (`venue` null) with the `location` and `location_precision` the core API decided on. `visibility`
 * is known only for the host's own shows (from `HostedShow`).
 */
export type ShowModel = Schemas["Show"] & { visibility?: string };
/** A show as its host sees it (`/me/shows` and the show mutations). */
export type HostedShowModel = Schemas["HostedShow"];
/** A user's full public profile. */
export type ProfileModel = Schemas["PublicProfile"];
/** A user's public profile, or the summary embedded in friends, requests and blocks. */
export type UserModel = ProfileModel | Schemas["UserSummary"];
export type FriendModel = Schemas["Friend"];
export type FriendRequestModel = Schemas["FriendRequest"];
export type BlockModel = Schemas["BlockedUser"];
/** A saved item with the show, venue or place filled in, tagged for `SavedItemTarget`. */
export interface SavedItemModel {
  saved_at: string;
  item: TaggedItem;
}
export type TaggedItem =
  | (ShowModel & { __typename: "Show" })
  | (VenueModel & { __typename: "Venue" })
  | (PlaceModel & { __typename: "Place" });
export type PlaceSubmissionModel = Schemas["PlaceSubmission"];
export type PlaceClaimModel = Schemas["PlaceClaim"];
/** Core API venue claim payload backing the GraphQL `VenueClaim` type. */
export type VenueClaimModel = Schemas["VenueClaim"];
/** `moderationQueue` has nothing of its own; its fields call the core API, which checks the viewer is an admin. */
export type ModerationQueueModel = Record<string, never>;
/** A notification as the core API stores it (`GET /me/notifications`). */
export type NotificationModel = Schemas["Notification"];
/** A notification's subject with its user or show loaded, tagged for `NotificationSubject`. */
export type NotificationSubjectModel =
  | { __typename: "FriendRequestNotification"; from: UserModel }
  | { __typename: "FriendAcceptedNotification"; user: UserModel }
  | { __typename: "ShowReminderNotification"; show: ShowModel }
  | { __typename: "ShowChangedNotification"; show: ShowModel; change: "CANCELLED" | "RESCHEDULED" };
/** The signed-in user (`GET /me`). */
export type ViewerModel = Schemas["MeResponse"];
/** `endCursor` may be a thunk, so batched `Venue.shows` only fetches a cursor when it is selected. */
export interface PageInfoModel {
  /** Cursor for the last item in the page, or a lazy loader for it. */
  endCursor: string | null | (() => Promise<string | null>);
  /** Whether another page of results follows this one. */
  hasNextPage: boolean;
}
