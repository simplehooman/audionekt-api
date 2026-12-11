import DataLoader from "dataloader";
import { unwrap, unwrapOrNull, type CoreApi, type CoreApiResult } from "./coreApi.ts";
import type { FriendshipState, SavedItemType } from "./generated/graphql.ts";
import { MAX_FIRST } from "./limits.ts";
import type { Logger } from "./logger.ts";
import type { FriendRequestModel, MetroModel, PlaceModel, ProfileModel, ShowModel, VenueModel, ViewerModel } from "./models.ts";

export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/** The viewer's friends and pending requests, keyed by the other user's id. */
export interface Relationships {
  friends: Set<string>;
  incoming: Map<string, FriendRequestModel>;
  outgoing: Map<string, FriendRequestModel>;
}

export function friendshipOf(relationships: Relationships, userId: string): FriendshipState {
  const id = userId.toLowerCase();
  if (relationships.friends.has(id)) return "FRIENDS";
  if (relationships.outgoing.has(id)) return "REQUESTED_BY_ME";
  if (relationships.incoming.has(id)) return "REQUESTED_BY_THEM";
  return "NONE";
}

type Page<T> = { items: T[]; next_cursor?: string | null };

/** Every page of a viewer list, 200 at a time; null when signed out. */
async function everyPage<T>(
  load: (query: { limit: number; cursor?: string }) => Promise<CoreApiResult<Page<T>>>,
  log: Logger,
): Promise<T[] | null> {
  const items: T[] = [];
  let cursor: string | undefined;
  do {
    const result = await load({ limit: MAX_FIRST, ...(cursor ? { cursor } : {}) });
    if (result.response.status === 401) return null;
    const page = unwrap(result, log);
    items.push(...page.items);
    cursor = page.next_cursor ?? undefined;
  } while (cursor !== undefined);
  return items;
}

/** A venue's shows in the default window, wanted `first` at a time. */
export interface ShowsKey {
  /** Identifier of the venue whose shows are being loaded. */
  venueId: string;
  /** Requested page size so the loader fetches at least `first + 1` shows. */
  first: number;
}

/** Request-scoped DataLoaders for batching core API lookups. */
export interface Loaders {
  /** Venues by id, via `GET /venues?ids=`; null for an unknown id. */
  venue: DataLoader<string, VenueModel | null>;
  /**
   * Shows in the default window (next 90 days, not cancelled) by venue, soonest first, via
   * `GET /shows?venue_ids=`. Each venue gets at least `first + 1` shows when it has them, so
   * callers can tell whether another page follows.
   */
  showsByVenue: DataLoader<ShowsKey, ShowModel[], string>;
  /**
   * Public profiles by id, via `GET /users?ids=`, as the viewer may see them; null for an unknown,
   * malformed or hidden id.
   */
  user: DataLoader<string, ProfileModel | null>;
  /**
   * Shows by id, whatever their date or status, via `GET /shows?ids=`, as the viewer may see them
   * (location included); null for an unknown, malformed or hidden id.
   */
  show: DataLoader<string, ShowModel | null>;
  /** `GET /me`, once per request; null when signed out. */
  me(): Promise<ViewerModel | null>;
  /**
   * The viewer's friends and pending requests, fetched once per request (`GET /friends` and
   * `GET /friends/requests` both ways, every page); null when signed out. The core API has no
   * batch friendship lookup, so this costs the same however many users a query lists.
   */
  relationships(): Promise<Relationships | null>;
  /** Forget `relationships` after a mutation changed them. */
  resetRelationships(): void;
  /** `User.friendship` by user id, from `relationships`; null when signed out. */
  friendship: DataLoader<string, FriendshipState | null>;
  /** Places by id, via `GET /places?ids=`; null for an unknown or malformed id. */
  place: DataLoader<string, PlaceModel | null>;
  /** Metros by id (a profile's `home_metro_id`), via `GET /metros?ids=`; null for an unknown or malformed id. */
  metro: DataLoader<string, MetroModel | null>;
  /**
   * Place details (`description`, `claimed_at`) by id, via `GET /places/{id}`. The core API has no
   * batch detail lookup, so this is one call per place.
   */
  placeDetail: DataLoader<string, PlaceModel | null>;
  /**
   * Whether the viewer saved an item, keyed by `SavedItemType:id`. The core API has no saved-item
   * lookup, so the first key of a type loads every saved item of that type (`GET /me/saved?type=`,
   * every page) and the rest are answered from it. False when signed out.
   */
  isSaved: DataLoader<SavedKey, boolean, string>;
  /** Forget saved items after `save` or `unsave`. */
  resetSaved(): void;
}

export interface SavedKey {
  type: SavedItemType;
  id: string;
}

export function createLoaders(coreApi: CoreApi, log: Logger): Loaders {
  let relationships: Promise<Relationships | null> | undefined;
  let me: Promise<ViewerModel | null> | undefined;
  let saved = new Map<SavedItemType, Promise<Set<string> | null>>();
  const savedIds = (type: SavedItemType) => {
    let ids = saved.get(type);
    if (!ids) {
      const query = (page: { limit: number; cursor?: string }) => ({ type: type.toLowerCase() as Lowercase<SavedItemType>, ...page });
      ids = everyPage((page) => coreApi.GET("/me/saved", { params: { query: query(page) } }), log).then((items) =>
        items === null ? null : new Set(items.map((item) => item.id.toLowerCase())),
      );
      saved.set(type, ids);
    }
    return ids;
  };
  const loadRelationships = async (): Promise<Relationships | null> => {
    const [friends, incoming, outgoing] = await Promise.all([
      everyPage((query) => coreApi.GET("/friends", { params: { query } }), log),
      everyPage((query) => coreApi.GET("/friends/requests", { params: { query: { ...query, direction: "incoming" } } }), log),
      everyPage((query) => coreApi.GET("/friends/requests", { params: { query: { ...query, direction: "outgoing" } } }), log),
    ]);
    if (friends === null || incoming === null || outgoing === null) return null;
    const byUser = (requests: FriendRequestModel[]) => new Map(requests.map((request) => [request.user.id.toLowerCase(), request]));
    return {
      friends: new Set(friends.map((friend) => friend.user.id.toLowerCase())),
      incoming: byUser(incoming),
      outgoing: byUser(outgoing),
    };
  };
  const loaders: Loaders = {
    venue: new DataLoader(
      async (ids) => {
        const page = unwrap(await coreApi.GET("/venues", { params: { query: { ids: [...ids] } } }), log);
        const byId = new Map(page.items.map((venue) => [venue.id, venue]));
        return ids.map((id) => byId.get(id) ?? null);
      },
      { maxBatchSize: MAX_FIRST },
    ),
    showsByVenue: new DataLoader(
      async (keys) => {
        const venueIds = [...new Set(keys.map((key) => key.venueId))];
        const wanted = Math.max(...keys.map((key) => key.first)) + 1;
        const byVenue = new Map<string, ShowModel[]>(venueIds.map((id) => [id, []]));
        // One page usually covers every venue; keep paging only while some venue may have more.
        let cursor: string | undefined;
        do {
          const query = { venue_ids: venueIds, limit: MAX_FIRST, ...(cursor ? { cursor } : {}) };
          const page = unwrap(await coreApi.GET("/shows", { params: { query } }), log);
          for (const show of page.items) if (show.venue) byVenue.get(show.venue.id)?.push(show);
          cursor = page.next_cursor ?? undefined;
        } while (cursor !== undefined && [...byVenue.values()].some((shows) => shows.length < wanted));
        return keys.map((key) => byVenue.get(key.venueId) ?? []);
      },
      { cacheKeyFn: (key) => `${key.venueId}:${key.first}`, maxBatchSize: MAX_FIRST },
    ),
    user: new DataLoader(
      async (ids) => {
        const valid = [...new Set(ids.filter((id) => UUID.test(id)).map((id) => id.toLowerCase()))];
        if (valid.length === 0) return ids.map(() => null);
        const page = unwrap(await coreApi.GET("/users", { params: { query: { ids: valid } } }), log);
        const byId = new Map(page.items.map((user) => [user.id.toLowerCase(), user]));
        return ids.map((id) => byId.get(id.toLowerCase()) ?? null);
      },
      { maxBatchSize: MAX_FIRST },
    ),
    show: new DataLoader(
      async (ids) => {
        const valid = [...new Set(ids.filter((id) => UUID.test(id)).map((id) => id.toLowerCase()))];
        if (valid.length === 0) return ids.map(() => null);
        const page = unwrap(await coreApi.GET("/shows", { params: { query: { ids: valid } } }), log);
        const byId = new Map(page.items.map((show) => [show.id.toLowerCase(), show]));
        return ids.map((id) => byId.get(id.toLowerCase()) ?? null);
      },
      { maxBatchSize: MAX_FIRST },
    ),
    me: () =>
      (me ??= (async () => {
        const result = await coreApi.GET("/me");
        return result.response.status === 401 ? null : unwrap(result, log);
      })()),
    relationships: () => (relationships ??= loadRelationships()),
    resetRelationships: () => {
      relationships = undefined;
      loaders.friendship.clearAll();
    },
    friendship: new DataLoader(async (ids) => {
      const known = await loaders.relationships();
      return ids.map((id) => (known === null ? null : friendshipOf(known, id)));
    }),
    place: new DataLoader(
      async (ids) => {
        const valid = [...new Set(ids.filter((id) => UUID.test(id)).map((id) => id.toLowerCase()))];
        if (valid.length === 0) return ids.map(() => null);
        const page = unwrap(await coreApi.GET("/places", { params: { query: { ids: valid } } }), log);
        const byId = new Map(page.items.map((place) => [place.id.toLowerCase(), place]));
        return ids.map((id) => byId.get(id.toLowerCase()) ?? null);
      },
      { maxBatchSize: MAX_FIRST },
    ),
    metro: new DataLoader(
      async (ids) => {
        const valid = [...new Set(ids.filter((id) => UUID.test(id)).map((id) => id.toLowerCase()))];
        if (valid.length === 0) return ids.map(() => null);
        const page = unwrap(await coreApi.GET("/metros", { params: { query: { ids: valid } } }), log);
        const byId = new Map(page.items.map((metro) => [metro.id.toLowerCase(), metro]));
        return ids.map((id) => byId.get(id.toLowerCase()) ?? null);
      },
      { maxBatchSize: MAX_FIRST },
    ),
    placeDetail: new DataLoader(async (ids) =>
      Promise.all(
        ids.map(async (id) =>
          UUID.test(id) ? unwrapOrNull(await coreApi.GET("/places/{id}", { params: { path: { id } } }), log) : null,
        ),
      ),
    ),
    isSaved: new DataLoader(
      async (keys) => {
        const types = [...new Set(keys.map((key) => key.type))];
        const byType = new Map(await Promise.all(types.map(async (type) => [type, await savedIds(type)] as const)));
        return keys.map((key) => byType.get(key.type)?.has(key.id.toLowerCase()) ?? false);
      },
      { cacheKeyFn: (key) => `${key.type}:${key.id.toLowerCase()}` },
    ),
    resetSaved: () => {
      saved = new Map();
      loaders.isSaved.clearAll();
    },
  };
  return loaders;
}
