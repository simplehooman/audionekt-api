import { BFF_CLIENT, type CoreApiResult } from "./coreApi.js";
import type { Context } from "./context.js";
import type {
  ClaimConflictError,
  MutationResolvers,
  ReviewConflictError,
  SavedItemType,
  UpdatePlaceInput,
} from "./generated/graphql.js";
import { UUID } from "./loaders.js";
import type { PlaceModel, TaggedItem } from "./models.js";
import { detail, invalidInput, notFound, resolveResult, unexpected, type Typed } from "./userErrors.js";

const coreType = (type: SavedItemType) => type.toLowerCase() as Lowercase<SavedItemType>;

/** The show, venue or place [id] as the viewer may see it, tagged for unions; null when gone or hidden. */
export async function savedItem(type: SavedItemType, id: string, { loaders }: Context): Promise<TaggedItem | null> {
  switch (type) {
    case "SHOW": {
      const show = await loaders.show.load(id);
      return show && { ...show, __typename: "Show" };
    }
    case "VENUE": {
      const venue = await loaders.venue.load(id);
      return venue && { ...venue, __typename: "Venue" };
    }
    case "PLACE": {
      const place = await loaders.place.load(id);
      return place && { ...place, __typename: "Place" };
    }
  }
}

/** A `409` with `existing_place_id` is a likely duplicate; any other `409` is [other]. */
async function conflict<T extends { __typename: string }>(
  result: CoreApiResult<unknown>,
  { loaders }: Context,
  other: (message: string) => T,
): Promise<ReturnType<typeof duplicate> | T> {
  const body = result.error as { existing_place_id?: unknown } | undefined;
  const message = detail(result) ?? "Conflict";
  if (typeof body?.existing_place_id === "string") return duplicate(message, await loaders.place.load(body.existing_place_id));
  return other(message);
}

function duplicate(message: string, existingPlace: PlaceModel | null) {
  return { __typename: "DuplicatePlaceError" as const, message, existingPlace };
}

const claimConflict = (message: string): Typed<ClaimConflictError> => ({ __typename: "ClaimConflictError", message });
const reviewConflict = (message: string): Typed<ReviewConflictError> => ({ __typename: "ReviewConflictError", message });

const CLEARABLE = {
  addressLine1: "address_line1",
  addressLine2: "address_line2",
  description: "description",
  website: "website",
  phone: "phone",
} as const;

/** Omitted fields stay as they are; an explicit null clears a clearable field. */
function placeUpdate(input: UpdatePlaceInput) {
  const body: Record<string, unknown> = {};
  if (input.name != null) body.name = input.name;
  if (input.category != null) body.category = input.category.toLowerCase();
  if (input.location != null) body.location = { lat: input.location.lat, lng: input.location.lng };
  for (const [field, key] of Object.entries(CLEARABLE) as [keyof typeof CLEARABLE, string][]) {
    if (field in input) body[key] = input[field] ?? null;
  }
  return body;
}

type Review = "approve" | "reject";

async function reviewSubmission(id: string, review: Review, note: string | null | undefined, context: Context) {
  if (!UUID.test(id)) return notFound(`No submission ${id}`);
  const params = { header: BFF_CLIENT, path: { id } };
  const body = note == null ? {} : { note };
  const result =
    review === "approve"
      ? await context.coreApi.POST("/places/submissions/{id}/approve", { params, body })
      : await context.coreApi.POST("/places/submissions/{id}/reject", { params, body });
  if (result.data) return result.data;
  if (result.response.status === 400) return invalidInput(result);
  if (result.response.status === 404) return notFound(`No submission ${id}`);
  if (result.response.status === 409) return conflict(result, context, reviewConflict);
  return unexpected(result, context);
}

async function reviewClaim(id: string, review: Review, note: string | null | undefined, context: Context) {
  if (!UUID.test(id)) return notFound(`No claim ${id}`);
  const params = { header: BFF_CLIENT, path: { id } };
  const body = note == null ? {} : { note };
  const result =
    review === "approve"
      ? await context.coreApi.POST("/places/claims/{id}/approve", { params, body })
      : await context.coreApi.POST("/places/claims/{id}/reject", { params, body });
  if (result.data) return result.data;
  if (result.response.status === 400) return invalidInput(result);
  if (result.response.status === 404) return notFound(`No claim ${id}`);
  if (result.response.status === 409) return reviewConflict(detail(result) ?? "Already reviewed");
  return unexpected(result, context);
}

/** `save` / `unsave`: the item afterwards, whose `isSaved` reflects the change. */
async function setSaved(type: SavedItemType, id: string, save: boolean, context: Context) {
  const missing = () => notFound(`No ${type.toLowerCase()} ${id}`);
  if (!UUID.test(id)) return missing();
  const params = { header: BFF_CLIENT, path: { type: coreType(type), id } };
  const result = save
    ? await context.coreApi.PUT("/me/saved/{type}/{id}", { params })
    : await context.coreApi.DELETE("/me/saved/{type}/{id}", { params });
  if (result.response.status === 404) return missing();
  if (!result.response.ok) return unexpected(result, context);
  context.loaders.resetSaved();
  return (await savedItem(type, id, context)) ?? missing();
}

export const placeMutations: MutationResolvers = {
  save: (_parent, { type, id }, context) => setSaved(type, id, true, context),
  unsave: (_parent, { type, id }, context) => setSaved(type, id, false, context),

  submitPlace: async (_parent, { input }, context) => {
    const { address } = input;
    const result = await context.coreApi.POST("/places/submissions", {
      params: { header: BFF_CLIENT },
      body: {
        name: input.name,
        category: input.category.toLowerCase() as Lowercase<typeof input.category>,
        location: { lat: input.location.lat, lng: input.location.lng },
        commercial_or_public: input.commercialOrPublic,
        description: input.description ?? null,
        website: input.website ?? null,
        phone: input.phone ?? null,
        address: address
          ? {
              line1: address.line1 ?? null,
              line2: address.line2 ?? null,
              city: address.city ?? null,
              state: address.state ?? null,
              postal_code: address.postalCode ?? null,
              country: address.country ?? null,
            }
          : null,
      },
    });
    if (result.data) return result.data;
    if (result.response.status === 400) return invalidInput(result);
    // The core API's only 409 here is a likely duplicate.
    if (result.response.status === 409) return conflict(result, context, (message) => duplicate(message, null));
    return unexpected(result, context);
  },

  claimPlace: async (_parent, { placeId, evidence }, context) => {
    if (!UUID.test(placeId)) return notFound(`No place ${placeId}`);
    const result = await context.coreApi.POST("/places/{id}/claims", {
      params: { header: BFF_CLIENT, path: { id: placeId } },
      body: { evidence },
    });
    if (result.data) return result.data;
    if (result.response.status === 400) return invalidInput(result);
    if (result.response.status === 404) return notFound(`No place ${placeId}`);
    if (result.response.status === 409) return claimConflict(detail(result) ?? "Already claimed");
    return unexpected(result, context);
  },

  updatePlace: async (_parent, { id, input }, context) => {
    if (!UUID.test(id)) return notFound(`No place ${id}`);
    const result = await context.coreApi.PATCH("/places/{id}", {
      params: { header: BFF_CLIENT, path: { id } },
      body: placeUpdate(input),
    });
    if (result.data) {
      const place: PlaceModel = result.data;
      context.loaders.placeDetail.clear(id).prime(id, place);
      return place;
    }
    if (result.response.status === 400) return invalidInput(result);
    if (result.response.status === 404) return notFound(`No place ${id}`);
    // 403 (not a manager, or a manager changing admin-only fields) stays a top-level FORBIDDEN.
    return unexpected(result, context);
  },

  approveSubmission: (_parent, { id, note }, context) => reviewSubmission(id, "approve", note, context),
  rejectSubmission: (_parent, { id, note }, context) => reviewSubmission(id, "reject", note, context),
  approveClaim: (_parent, { id, note }, context) => reviewClaim(id, "approve", note, context),
  rejectClaim: (_parent, { id, note }, context) => reviewClaim(id, "reject", note, context),
};

export const placeResultTypes = {
  SaveResult: { __resolveType: resolveResult("NotFoundError")<"Show" | "Venue" | "Place"> },
  SavedItemTarget: { __resolveType: resolveResult("Show")<"Venue" | "Place"> },
  SubmitPlaceResult: { __resolveType: resolveResult("PlaceSubmission")<"InvalidInputError" | "DuplicatePlaceError"> },
  ClaimPlaceResult: {
    __resolveType: resolveResult("PlaceClaim")<"InvalidInputError" | "NotFoundError" | "ClaimConflictError">,
  },
  UpdatePlaceResult: { __resolveType: resolveResult("Place")<"InvalidInputError" | "NotFoundError"> },
  ReviewSubmissionResult: {
    __resolveType: resolveResult("PlaceSubmission")<
      "InvalidInputError" | "NotFoundError" | "DuplicatePlaceError" | "ReviewConflictError"
    >,
  },
  ReviewClaimResult: {
    __resolveType: resolveResult("PlaceClaim")<"InvalidInputError" | "NotFoundError" | "ReviewConflictError">,
  },
};
