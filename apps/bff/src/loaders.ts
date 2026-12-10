import DataLoader from "dataloader";
import { unwrap, type CoreApi } from "./coreApi.js";
import { MAX_FIRST } from "./limits.js";
import type { Logger } from "./logger.js";
import { atVenue, type ShowModel, type UserModel, type VenueModel } from "./models.js";

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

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
  user: DataLoader<string, UserModel | null>;
}

export function createLoaders(coreApi: CoreApi, log: Logger): Loaders {
  return {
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
          for (const show of page.items.filter(atVenue)) byVenue.get(show.venue.id)?.push(show);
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
  };
}
