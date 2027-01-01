import { BFF_CLIENT } from "./coreApi.ts";
import type { Context } from "./context.ts";
import type {
  ClaimConflictError,
  ForbiddenError,
  MutationResolvers,
  ReviewConflictError,
  UpdateVenueInput,
} from "./generated/graphql.ts";
import { UUID } from "./loaders.ts";
import type { VenueModel } from "./models.ts";
import { detail, invalidInput, notFound, resolveResult, unexpected, type Typed } from "./userErrors.ts";

/** Admin moderation action on a venue claim. */
type Review = "approve" | "reject";

const claimConflict = (message: string): Typed<ClaimConflictError> => ({ __typename: "ClaimConflictError", message });
const forbidden = (message: string): Typed<ForbiddenError> => ({ __typename: "ForbiddenError", message });
const reviewConflict = (message: string): Typed<ReviewConflictError> => ({ __typename: "ReviewConflictError", message });

const CLEARABLE = {
  addressLine1: "address_line1",
  addressLine2: "address_line2",
  description: "description",
  website: "website",
} as const;

/** Omitted fields stay as they are; an explicit null clears a clearable field. */
function venueUpdate(input: UpdateVenueInput) {
  const body: Record<string, unknown> = {};
  if (input.name != null) body.name = input.name;
  if (input.location != null) body.location = { lat: input.location.lat, lng: input.location.lng };
  for (const [field, key] of Object.entries(CLEARABLE) as [keyof typeof CLEARABLE, string][]) {
    if (field in input) body[key] = input[field] ?? null;
  }
  return body;
}

async function reviewVenueClaim(id: string, review: Review, note: string | null | undefined, context: Context) {
  if (!UUID.test(id)) return notFound(`No claim ${id}`);
  const params = { header: BFF_CLIENT, path: { id } };
  const body = note == null ? {} : { note };
  const result =
    review === "approve"
      ? await context.coreApi.POST("/venues/claims/{id}/approve", { params, body })
      : await context.coreApi.POST("/venues/claims/{id}/reject", { params, body });
  if (result.data) return result.data;
  if (result.response.status === 400) return invalidInput(result);
  if (result.response.status === 404) return notFound(`No claim ${id}`);
  if (result.response.status === 409) return reviewConflict(detail(result) ?? "Already reviewed");
  return unexpected(result, context);
}

export const venueMutations: MutationResolvers = {
  claimVenue: async (_parent, { venueId, evidence }, context) => {
    if (!UUID.test(venueId)) return notFound(`No venue ${venueId}`);
    const result = await context.coreApi.POST("/venues/{id}/claims", {
      params: { header: BFF_CLIENT, path: { id: venueId } },
      body: { evidence },
    });
    if (result.data) return result.data;
    if (result.response.status === 400) return invalidInput(result);
    if (result.response.status === 404) return notFound(`No venue ${venueId}`);
    if (result.response.status === 409) return claimConflict(detail(result) ?? "Already claimed");
    return unexpected(result, context);
  },

  updateVenue: async (_parent, { id, input }, context) => {
    if (!UUID.test(id)) return notFound(`No venue ${id}`);
    const result = await context.coreApi.PATCH("/venues/{id}", {
      params: { header: BFF_CLIENT, path: { id } },
      body: venueUpdate(input),
    });
    if (result.data) {
      const venue: VenueModel = result.data;
      context.loaders.venue.clear(id).prime(id, venue);
      return venue;
    }
    if (result.response.status === 400) return invalidInput(result);
    if (result.response.status === 403) return forbidden(detail(result) ?? "Forbidden");
    if (result.response.status === 404) return notFound(`No venue ${id}`);
    return unexpected(result, context);
  },

  approveVenueClaim: (_parent, { id, note }, context) => reviewVenueClaim(id, "approve", note, context),
  rejectVenueClaim: (_parent, { id, note }, context) => reviewVenueClaim(id, "reject", note, context),
};

export const venueResultTypes = {
  ClaimVenueResult: {
    __resolveType: resolveResult("VenueClaim")<"InvalidInputError" | "NotFoundError" | "ClaimConflictError">,
  },
  UpdateVenueResult: {
    __resolveType: resolveResult("Venue")<"InvalidInputError" | "NotFoundError" | "ForbiddenError">,
  },
  ReviewVenueClaimResult: {
    __resolveType: resolveResult("VenueClaim")<"InvalidInputError" | "NotFoundError" | "ReviewConflictError">,
  },
};
