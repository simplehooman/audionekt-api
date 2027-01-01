import type { GraphQLResolveInfo } from "graphql";
import { areaQuery } from "./area.ts";
import { connection, emptyConnection } from "./connection.ts";
import type { Context } from "./context.ts";
import { unwrap, unwrapOrNull, type CoreApi } from "./coreApi.ts";
import type {
  LocationPrecision,
  ModerationStatus,
  PlaceCategory,
  Resolvers,
  SavedItemType,
  ShowStatus,
  ShowVisibility,
  TimeWindowInput,
  UserRole,
} from "./generated/graphql.ts";
import type { Logger } from "./logger.ts";
import { mapConfig } from "./mapConfig.ts";
import {
  type BlockModel,
  type FriendModel,
  type FriendRequestModel,
  type PlaceClaimModel,
  type PlaceModel,
  type PlaceSubmissionModel,
  type SavedItemModel,
  type ShowModel,
  type UserModel,
  type VenueClaimModel,
  type VenueModel,
} from "./models.ts";
import { DateScalar, DateTimeScalar, GeoJSONScalar } from "./scalars.ts";
import { notificationMutations, notificationResolvers, notificationResultTypes, viewerNotificationFields } from "./notifications.ts";
import { placeMutations, placeResultTypes, savedItem } from "./places.ts";
import { asShow, showMutations, showResultTypes } from "./shows.ts";
import { socialMutations, socialResultTypes } from "./social.ts";
import { venueMutations, venueResultTypes } from "./venues.ts";
import { selectedFields, selects } from "./selection.ts";

/** Fields of the venue summary embedded in every show; selecting only these needs no venue lookup. */
const VENUE_SUMMARY_FIELDS = new Set(["id", "name", "location", "__typename"]);

function windowQuery(window: TimeWindowInput | null | undefined): { from?: string; to?: string } {
  return { ...(window?.from ? { from: window.from } : {}), ...(window?.to ? { to: window.to } : {}) };
}

function statusQuery(statuses: readonly ShowStatus[] | null | undefined): { status?: string[] } {
  return statuses?.length ? { status: statuses.map((status) => status.toLowerCase()) } : {};
}

function page(first: number | null | undefined, after: string | null | undefined, fallback: number) {
  return { limit: first ?? fallback, ...(after ? { cursor: after } : {}) };
}

/** One page of a venue's shows with explicit arguments: one core API call per venue. */
async function venueShows(coreApi: CoreApi, log: Logger, query: Record<string, unknown> & { limit: number }) {
  return connection(unwrap(await coreApi.GET("/shows", { params: { query } }), log));
}

/** Profile fields shared by `User` and `Viewer`. */
const profileFields = {
  displayName: ({ display_name }: UserModel) => display_name,
  avatarUrl: ({ avatar_url }: UserModel) => avatar_url ?? null,
};

/** The full profile behind [user], which may be the summary embedded in friends, requests and blocks. */
async function fullProfile(user: UserModel, { loaders }: Context) {
  return "roles" in user ? user : await loaders.user.load(user.id);
}

const moderationStatus = ({ status }: { status: string }) => status.toUpperCase() as ModerationStatus;

function distance(row: { distance_m?: number | null } | object): number | null {
  return "distance_m" in row ? (row.distance_m ?? null) : null;
}

export const resolvers: Resolvers = {
  DateTime: DateTimeScalar,
  Date: DateScalar,
  GeoJSON: GeoJSONScalar,
  Query: {
    viewer: (_parent, _args, { loaders }) => loaders.me(),
    user: (_parent, { id }, { loaders }) => loaders.user.load(id),
    userByHandle: async (_parent, { handle }, { coreApi, log, loaders }) => {
      const user = unwrapOrNull(
        await coreApi.GET("/users/by-handle/{handle}", { params: { path: { handle } } }),
        log,
      );
      if (user) loaders.user.prime(user.id, user);
      return user;
    },
    nearestMetro: async (_parent, { point }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/metros/nearest", { params: { query: { lat: point.lat, lng: point.lng } } }), log),
    metro: async (_parent, { slug }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/metros/{slug}", { params: { path: { slug } } }), log),
    places: async (_parent, { area, categories, first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<PlaceModel>();
      const query = {
        ...areaQuery(area),
        ...(categories?.length ? { category: categories.map((category) => category.toLowerCase()) } : {}),
        ...page(first, after, 50),
      };
      return connection(unwrap(await coreApi.GET("/places", { params: { query } }), log));
    },
    place: async (_parent, { id }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/places/{id}", { params: { path: { id } } }), log),
    venues: async (_parent, { area, hasUpcomingShows, first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<VenueModel>();
      const query = {
        ...areaQuery(area),
        ...(hasUpcomingShows != null ? { has_upcoming_shows: hasUpcomingShows } : {}),
        ...page(first, after, 50),
      };
      return connection(unwrap(await coreApi.GET("/venues", { params: { query } }), log));
    },
    venue: async (_parent, { id }, { coreApi, log }) =>
      unwrapOrNull(await coreApi.GET("/venues/{id}", { params: { path: { id } } }), log),
    shows: async (_parent, { area, window, genres, statuses, first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<ShowModel>();
      const query = {
        ...areaQuery(area),
        ...windowQuery(window),
        ...(genres?.length ? { genre: [...genres] } : {}),
        ...statusQuery(statuses),
        ...page(first, after, 50),
      };
      return connection(unwrap(await coreApi.GET("/shows", { params: { query } }), log));
    },
    show: async (_parent, { id }, { coreApi, log }) => unwrapOrNull(await coreApi.GET("/shows/{id}", { params: { path: { id } } }), log),
    mapConfig: (_parent, _args, { config }) => mapConfig(config),
    // 404 when signed out or the diy-shows flag is off for the viewer.
    waiver: async (_parent, _args, { coreApi, log }) => unwrapOrNull(await coreApi.GET("/shows/waiver"), log),
    moderationQueue: () => ({}),
    clientConfig: (_parent, _args, { config }) => ({ realtimeUrl: config.realtimePublicUrl }),
  },
  Mutation: { ...socialMutations, ...showMutations, ...placeMutations, ...venueMutations, ...notificationMutations },
  ...socialResultTypes,
  ...showResultTypes,
  ...placeResultTypes,
  ...venueResultTypes,
  ...notificationResultTypes,
  ...notificationResolvers,
  // The core API answers 403 to non-admins; that becomes a top-level FORBIDDEN.
  ModerationQueue: {
    submissions: async (_queue, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<PlaceSubmissionModel>();
      const query = page(first, after, 50);
      return connection(unwrap(await coreApi.GET("/places/submissions/pending", { params: { query } }), log));
    },
    claims: async (_queue, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<PlaceClaimModel>();
      const query = page(first, after, 50);
      return connection(unwrap(await coreApi.GET("/places/claims/pending", { params: { query } }), log));
    },
    venueClaims: async (_queue, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<VenueClaimModel>();
      const query = page(first, after, 50);
      return connection(unwrap(await coreApi.GET("/venues/claims/pending", { params: { query } }), log));
    },
  },
  SavedItem: {
    savedAt: ({ saved_at }) => saved_at,
  },
  PlaceSubmission: {
    status: moderationStatus,
    category: ({ category }) => category.toUpperCase() as PlaceCategory,
    description: ({ description }) => description ?? null,
    website: ({ website }) => website ?? null,
    phone: ({ phone }) => phone ?? null,
    place: ({ place_id }, _args, { loaders }) => (place_id ? loaders.place.load(place_id) : null),
    submitter: ({ submitter_id }, _args, { loaders }) => loaders.user.load(submitter_id),
    reviewNote: ({ review_note }) => review_note ?? null,
    reviewedAt: ({ reviewed_at }) => reviewed_at ?? null,
    createdAt: ({ created_at }) => created_at,
  },
  PlaceClaim: {
    status: moderationStatus,
    place: ({ place_id }, _args, { loaders }) => loaders.place.load(place_id),
    placeName: ({ place_name }) => place_name,
    claimant: ({ claimant_id }, _args, { loaders }) => loaders.user.load(claimant_id),
    reviewNote: ({ review_note }) => review_note ?? null,
    reviewedAt: ({ reviewed_at }) => reviewed_at ?? null,
    createdAt: ({ created_at }) => created_at,
  },
  VenueClaim: {
    status: moderationStatus,
    venue: ({ venue_id }, _args, { loaders }) => loaders.venue.load(venue_id),
    claimant: ({ claimant_id }, _args, { loaders }) => loaders.user.load(claimant_id),
    reviewNote: ({ review_note }) => review_note ?? null,
    reviewedAt: ({ reviewed_at }) => reviewed_at ?? null,
    createdAt: ({ created_at }) => created_at,
  },
  User: {
    ...profileFields,
    // Friends, requests and blocks embed a summary; the rest of the profile is one batched lookup.
    bio: async (user, _args, context) => (await fullProfile(user, context))?.bio ?? null,
    roles: async (user, _args, context) =>
      ((await fullProfile(user, context))?.roles ?? []).map((role) => role.toUpperCase() as UserRole),
    genres: async (user, _args, context) => (await fullProfile(user, context))?.genres ?? [],
    links: async (user, _args, context) => (await fullProfile(user, context))?.links ?? [],
    homeMetro: async (user, _args, context) => {
      const metroId = (await fullProfile(user, context))?.home_metro_id;
      return metroId ? context.loaders.metro.load(metroId) : null;
    },
    friendship: (user, _args, { loaders }) => loaders.friendship.load(user.id),
  },
  Viewer: {
    ...profileFields,
    bio: ({ bio }) => bio ?? null,
    roles: ({ roles }) => roles.map((role) => role.toUpperCase() as UserRole),
    homeMetro: ({ home_metro_id }, _args, { loaders }) => (home_metro_id ? loaders.metro.load(home_metro_id) : null),
    isAdmin: ({ is_admin }) => is_admin,
    createdAt: ({ created_at }) => created_at,
    features: ({ features }) => {
      const flags = features as Record<string, boolean>;
      return { diyShows: Boolean(flags["diy-shows"]), venueShows: Boolean(flags["venue-shows"]) };
    },
    user: (me) => me,
    friends: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<FriendModel>();
      return connection(unwrap(await coreApi.GET("/friends", { params: { query: page(first, after, 50) } }), log));
    },
    incomingRequests: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<FriendRequestModel>();
      const query = { direction: "incoming" as const, ...page(first, after, 50) };
      return connection(unwrap(await coreApi.GET("/friends/requests", { params: { query } }), log));
    },
    outgoingRequests: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<FriendRequestModel>();
      const query = { direction: "outgoing" as const, ...page(first, after, 50) };
      return connection(unwrap(await coreApi.GET("/friends/requests", { params: { query } }), log));
    },
    blocks: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<BlockModel>();
      return connection(unwrap(await coreApi.GET("/blocks", { params: { query: page(first, after, 50) } }), log));
    },
    hostedShows: async (_viewer, { first, after }, context) => {
      if (first === 0) return emptyConnection<ShowModel>();
      const result = await context.coreApi.GET("/me/shows", { params: { query: page(first, after, 50) } });
      // 404: the diy-shows flag is off for the viewer.
      if (result.response.status === 404) return emptyConnection<ShowModel>();
      const hosted = unwrap(result, context.log);
      const items = await Promise.all(hosted.items.map((show) => asShow(show, context)));
      return connection({ items, next_cursor: hosted.next_cursor ?? null });
    },
    // Items are filled in through the batched show, venue and place loaders; ones gone since are left out.
    saved: async (_viewer, { type, first, after }, context) => {
      if (first === 0) return emptyConnection<SavedItemModel>();
      const query = { ...(type ? { type: type.toLowerCase() as Lowercase<typeof type> } : {}), ...page(first, after, 50) };
      const saved = unwrap(await context.coreApi.GET("/me/saved", { params: { query } }), context.log);
      const items = await Promise.all(
        saved.items.map(async ({ type: itemType, id, saved_at }) => {
          const item = await savedItem(itemType.toUpperCase() as SavedItemType, id, context);
          return item && { saved_at, item };
        }),
      );
      return connection({ items: items.filter((item) => item !== null), next_cursor: saved.next_cursor ?? null });
    },
    submissions: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<PlaceSubmissionModel>();
      return connection(unwrap(await coreApi.GET("/me/submissions", { params: { query: page(first, after, 50) } }), log));
    },
    claims: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<PlaceClaimModel>();
      return connection(unwrap(await coreApi.GET("/me/claims", { params: { query: page(first, after, 50) } }), log));
    },
    venueClaims: async (_viewer, { first, after }, { coreApi, log }) => {
      if (first === 0) return emptyConnection<VenueClaimModel>();
      return connection(unwrap(await coreApi.GET("/me/venue-claims", { params: { query: page(first, after, 50) } }), log));
    },
    ...viewerNotificationFields,
  },
  Friend: {
    since: ({ since }) => since,
  },
  FriendRequest: {
    createdAt: ({ created_at }) => created_at,
  },
  Block: {
    blockedAt: ({ created_at }) => created_at,
  },
  Metro: {
    // geometry=true only when the query selects Neighborhood.boundary.
    neighborhoods: async ({ slug }, _args, { coreApi, log }, info) => {
      const geometry = selects(info, "boundary");
      const result = unwrap(
        await coreApi.GET("/metros/{slug}/neighborhoods", { params: { path: { slug }, query: { geometry } } }),
        log,
      );
      return result.items;
    },
  },
  Neighborhood: {
    boundary: ({ geometry }) => geometry ?? null,
  },
  Place: {
    category: ({ category }) => category.toUpperCase() as PlaceCategory,
    distanceM: distance,
    // On list rows and the detail alike.
    description: ({ description }) => description ?? null,
    claimedAt: ({ claimed_at }) => claimed_at ?? null,
    isSaved: ({ id }, _args, { loaders }) => loaders.isSaved.load({ type: "PLACE", id }),
  },
  Address: {
    postalCode: ({ postal_code }) => postal_code ?? null,
  },
  Venue: {
    address: (venue) => ("address" in venue ? venue.address : null),
    url: (venue) => ("url" in venue ? (venue.url ?? null) : null),
    imageUrl: (venue) => ("image_url" in venue ? (venue.image_url ?? null) : null),
    description: (venue) => ("description" in venue ? (venue.description ?? null) : null),
    sources: (venue) => ("sources" in venue ? (venue.sources ?? []) : []),
    claimedAt: (venue) => ("claimed_at" in venue ? (venue.claimed_at ?? null) : null),
    isManagedByViewer: (venue) => ("is_managed_by_viewer" in venue ? venue.is_managed_by_viewer : false),
    distanceM: distance,
    isSaved: ({ id }, _args, { loaders }) => loaders.isSaved.load({ type: "VENUE", id }),
    // The default window is batched across every venue being resolved (one core API call);
    // any argument (window, statuses, after) means one call per venue.
    shows: async (venue, { window, statuses, first, after }, { coreApi, log, loaders }) => {
      const limit = first ?? 20;
      if (limit === 0) return emptyConnection<ShowModel>();
      if (window || statuses || after) {
        const query = { venue_ids: [venue.id], ...windowQuery(window), ...statusQuery(statuses), ...page(limit, after, 20) };
        return venueShows(coreApi, log, query);
      }
      const shows = await loaders.showsByVenue.load({ venueId: venue.id, first: limit });
      const hasNextPage = shows.length > limit;
      // The core API's cursors are opaque, so the venue's own cursor costs a call, made only when selected.
      const endCursor = hasNextPage
        ? async () => (await venueShows(coreApi, log, { venue_ids: [venue.id], limit })).pageInfo.endCursor
        : null;
      return { nodes: shows.slice(0, limit), pageInfo: { endCursor, hasNextPage } };
    },
  },
  Show: {
    startsAt: ({ starts_at }) => starts_at,
    localDate: ({ local_date }) => local_date,
    timeTba: ({ time_tba }) => time_tba,
    status: ({ status }) => status.toUpperCase() as ShowStatus,
    subGenre: ({ sub_genre }) => sub_genre ?? null,
    ticketUrl: ({ ticket_url }) => ticket_url ?? null,
    imageUrl: ({ image_url }) => image_url ?? null,
    distanceM: distance,
    venue: async ({ venue }, _args, { loaders }, info: GraphQLResolveInfo) => {
      if (!venue) return null;
      if ([...selectedFields(info)].every((field) => VENUE_SUMMARY_FIELDS.has(field))) return venue;
      return (await loaders.venue.load(venue.id)) ?? venue;
    },
    // Passed through as the core API decided them for this viewer; never derived or rounded here.
    location: ({ location }) => location,
    locationPrecision: ({ location_precision }) => location_precision.toUpperCase() as LocationPrecision,
    host: ({ host_user_id }, _args, { loaders }) => (host_user_id ? loaders.user.load(host_user_id) : null),
    isUserCreated: ({ host_user_id }) => host_user_id != null,
    isVerifiedVenueShow: ({ is_verified_venue_show }) => is_verified_venue_show,
    description: ({ description }) => description ?? null,
    endsAt: ({ ends_at }) => ends_at ?? null,
    visibility: ({ host_user_id, visibility }) =>
      host_user_id == null ? "PUBLIC" : visibility ? (visibility.toUpperCase() as ShowVisibility) : null,
    isSaved: ({ id }, _args, { loaders }) => loaders.isSaved.load({ type: "SHOW", id }),
  },
  PageInfo: {
    endCursor: ({ endCursor }) => (typeof endCursor === "function" ? endCursor() : endCursor),
  },
};
