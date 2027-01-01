import { GraphQLError } from "graphql";
import { BFF_CLIENT, type CoreApiResult } from "./coreApi.ts";
import type { Context } from "./context.ts";
import type {
  CreateShowInput,
  FeatureDisabled,
  MutationResolvers,
  ShowCancelledError,
  UpdateShowInput,
} from "./generated/graphql.ts";
import { UUID } from "./loaders.ts";
import type { HostedShowModel, ShowModel } from "./models.ts";
import { invalidInput, notFound, resolveResult, unexpected, type Typed } from "./userErrors.ts";

const DIY_FLAG = "diy-shows";
const VENUE_FLAG = "venue-shows";

/** FeatureDisabled when the core API has both show-creation flags off for the viewer; signed out is a top-level error. */
async function featureDisabled({ loaders }: Context): Promise<Typed<FeatureDisabled> | null> {
  const me = await loaders.me();
  if (!me) throw new GraphQLError("Sign in first", { extensions: { code: "UNAUTHENTICATED" } });
  const flags = me.features as Record<string, boolean>;
  if (flags[DIY_FLAG] || flags[VENUE_FLAG]) return null;
  return { __typename: "FeatureDisabled", message: "User-created shows aren't available to you yet", feature: DIY_FLAG };
}

/**
 * [hosted] as the viewer sees it. The BFF never picks or rounds a location: it reloads the show
 * through `GET /shows?ids=`, where the core API decides the point and precision. Only
 * `visibility` comes from the host's copy, because the public show doesn't carry it.
 */
export async function asShow(hosted: HostedShowModel, { loaders }: Context): Promise<ShowModel> {
  loaders.show.clear(hosted.id);
  const show = await loaders.show.load(hosted.id);
  if (!show) throw new GraphQLError("Internal server error", { extensions: { code: "INTERNAL_SERVER_ERROR" } });
  return { ...show, visibility: hosted.visibility };
}

const lower = <T extends string>(value: T | null | undefined) => (value == null ? undefined : (value.toLowerCase() as Lowercase<T>));

/** Fields shared by both inputs that are left unchanged when null. */
function common(input: CreateShowInput | UpdateShowInput) {
  const body = {
    name: input.name ?? undefined,
    starts_at: input.startsAt ?? undefined,
    venue_id: input.venueId ?? undefined,
    location: input.location ? { lat: input.location.lat, lng: input.location.lng } : undefined,
    visibility: lower(input.visibility),
    reveal_exact_to: lower(input.revealExactTo),
    waiver_version: input.waiverVersion ?? undefined,
    performers: input.performers ? [...input.performers] : undefined,
  };
  return Object.fromEntries(Object.entries(body).filter(([, value]) => value !== undefined)) as Partial<typeof body>;
}

const CLEARABLE = { description: "description", endsAt: "ends_at", genre: "genre", ticketUrl: "ticket_url" } as const;

/** `description`, `endsAt`, `genre`, `ticketUrl`: [clear] sends an explicit null as null (PATCH clears). */
function clearable(input: CreateShowInput | UpdateShowInput, clear: boolean) {
  const body: Partial<Record<(typeof CLEARABLE)[keyof typeof CLEARABLE], string | null>> = {};
  for (const [field, key] of Object.entries(CLEARABLE) as [keyof typeof CLEARABLE, (typeof CLEARABLE)[keyof typeof CLEARABLE]][]) {
    if (!(field in input)) continue;
    const value = input[field];
    if (value != null) body[key] = value;
    else if (clear) body[key] = null;
  }
  return body;
}

/** After `PATCH`/`cancel`: the shared 400/404/409 mapping. */
function hostFailure(result: CoreApiResult<unknown>, id: string, context: Context) {
  if (result.response.status === 400) return invalidInput(result);
  if (result.response.status === 404) return notFound(`No show ${id} hosted by you`);
  if (result.response.status === 409) {
    const cancelled: Typed<ShowCancelledError> = { __typename: "ShowCancelledError", message: "This show is cancelled" };
    return cancelled;
  }
  return unexpected(result, context);
}

export const showMutations: MutationResolvers = {
  createShow: async (_parent, { input }, context) => {
    const disabled = await featureDisabled(context);
    if (disabled) return disabled;
    const result = await context.coreApi.POST("/shows", {
      params: { header: BFF_CLIENT },
      body: { ...common(input), ...clearable(input, false) },
    });
    if (result.data) return asShow(result.data, context);
    if (result.response.status === 400) return invalidInput(result);
    if (result.response.status === 404) {
      const me = await context.loaders.me();
      const flags = (me?.features ?? {}) as Record<string, boolean>;
      const flag = flags[DIY_FLAG] ? VENUE_FLAG : DIY_FLAG;
      return { __typename: "FeatureDisabled", message: "This show feature isn't available to you yet", feature: flag };
    }
    return unexpected(result, context);
  },

  updateShow: async (_parent, { id, input }, context) => {
    const disabled = await featureDisabled(context);
    if (disabled) return disabled;
    if (!UUID.test(id)) return notFound(`No show ${id} hosted by you`);
    const result = await context.coreApi.PATCH("/shows/{id}", {
      params: { header: BFF_CLIENT, path: { id } },
      body: { ...common(input), ...clearable(input, true) },
    });
    if (result.data) return asShow(result.data, context);
    return hostFailure(result, id, context);
  },

  cancelShow: async (_parent, { id }, context) => {
    const disabled = await featureDisabled(context);
    if (disabled) return disabled;
    if (!UUID.test(id)) return notFound(`No show ${id} hosted by you`);
    const result = await context.coreApi.POST("/shows/{id}/cancel", { params: { header: BFF_CLIENT, path: { id } } });
    if (result.data) return asShow(result.data, context);
    if (result.response.status === 404) return notFound(`No show ${id} hosted by you`);
    return unexpected(result, context);
  },
};

export const showResultTypes = {
  CreateShowResult: { __resolveType: resolveResult("Show")<"FeatureDisabled" | "InvalidInputError"> },
  UpdateShowResult: {
    __resolveType: resolveResult("Show")<"FeatureDisabled" | "InvalidInputError" | "NotFoundError" | "ShowCancelledError">,
  },
  CancelShowResult: { __resolveType: resolveResult("Show")<"FeatureDisabled" | "NotFoundError"> },
};
