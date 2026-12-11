import { BFF_CLIENT, toGraphQLError, type CoreApiResult } from "./coreApi.js";
import type { Context } from "./context.js";
import type {
  BlockedError,
  FriendshipConflictError,
  FriendshipState,
  HandleTakenError,
  InvalidInputError,
  MutationResolvers,
  NotFoundError,
} from "./generated/graphql.js";
import { friendshipOf, UUID } from "./loaders.js";
import type { FriendRequestModel, UserModel } from "./models.js";

type Typed<T extends { __typename?: string }> = T & { __typename: NonNullable<T["__typename"]> };

function notFound(message: string): Typed<NotFoundError> {
  return { __typename: "NotFoundError", message };
}

function conflict(message: string, state: FriendshipState): Typed<FriendshipConflictError> {
  return { __typename: "FriendshipConflictError", message, state };
}

/** The core API's problem+json `detail`, if any. */
function detail(result: CoreApiResult<unknown>): string | undefined {
  const body = result.error;
  return typeof body === "object" && body !== null && "detail" in body && typeof body.detail === "string" ? body.detail : undefined;
}

/** A failure the mutation doesn't expect: a top-level GraphQL error. */
function unexpected(result: CoreApiResult<unknown>, { log }: Context): never {
  throw toGraphQLError(result.response, result.error, log);
}

/** The mutation changed where the viewer stands with [user]; later fields in this request see it. */
function changed(user: UserModel, friendship: FriendshipState, { loaders }: Context): UserModel {
  loaders.resetRelationships();
  loaders.friendship.prime(user.id, friendship);
  loaders.user.clear(user.id);
  return user;
}

/** [userId]'s profile after a mutation; NotFoundError when the viewer can't see them. */
async function afterChange(userId: string, friendship: FriendshipState, context: Context) {
  context.loaders.user.clear(userId);
  const user = await context.loaders.user.load(userId);
  return user ? changed(user, friendship, context) : notFound(`No user ${userId}`);
}

/** A pending request the viewer received ([incoming]) or sent, by id. */
async function pendingRequest(requestId: string, incoming: boolean, { loaders }: Context): Promise<FriendRequestModel | undefined> {
  const relationships = await loaders.relationships();
  const requests = incoming ? relationships?.incoming : relationships?.outgoing;
  return [...(requests?.values() ?? [])].find((request) => request.id.toLowerCase() === requestId.toLowerCase());
}

const SNAKE_TO_INPUT: Record<string, string> = { display_name: "displayName" };

export const mutations: MutationResolvers = {
  updateProfile: async (_parent, { input }, context) => {
    const result = await context.coreApi.PATCH("/me", {
      params: { header: BFF_CLIENT },
      body: {
        ...(input.handle != null ? { handle: input.handle } : {}),
        ...(input.displayName != null ? { display_name: input.displayName } : {}),
        // Explicit null clears the bio; omitted leaves it.
        ...("bio" in input ? { bio: input.bio ?? null } : {}),
        ...(input.roles != null ? { roles: input.roles.map((role) => role.toLowerCase() as Lowercase<typeof role>) } : {}),
        ...(input.genres != null ? { genres: [...input.genres] } : {}),
        ...(input.links != null ? { links: input.links.map(({ label, url }) => ({ label, url })) } : {}),
      },
    });
    if (result.data) {
      context.loaders.user.clear(result.data.id);
      return result.data;
    }
    if (result.response.status === 409) {
      const taken: Typed<HandleTakenError> = {
        __typename: "HandleTakenError",
        message: detail(result) ?? "That handle is taken",
        handle: input.handle ?? "",
      };
      return taken;
    }
    if (result.response.status === 400) {
      const body = result.error as { field?: unknown } | undefined;
      const field = typeof body?.field === "string" ? (SNAKE_TO_INPUT[body.field] ?? body.field) : null;
      const invalid: Typed<InvalidInputError> = { __typename: "InvalidInputError", message: detail(result) ?? "Invalid input", field };
      return invalid;
    }
    return unexpected(result, context);
  },

  sendFriendRequest: async (_parent, { userId }, context) => {
    if (!UUID.test(userId)) return notFound(`No user ${userId}`);
    const result = await context.coreApi.POST("/friends/requests", {
      params: { header: BFF_CLIENT },
      body: { user_id: userId },
    });
    if (result.data) {
      // 201: a new request. 200: they had already asked, so this accepted theirs.
      return changed(result.data.user, result.response.status === 201 ? "REQUESTED_BY_ME" : "FRIENDS", context);
    }
    if (result.response.status === 404) return notFound(`No user ${userId}`);
    if (result.response.status === 409) {
      // Nothing changed, so the relationships say why: already friends or asked, or else blocked.
      const relationships = await context.loaders.relationships();
      const state = relationships ? friendshipOf(relationships, userId) : "NONE";
      if (state === "FRIENDS" || state === "REQUESTED_BY_ME") {
        return conflict(state === "FRIENDS" ? "You are already friends" : "You already sent this user a friend request", state);
      }
      const blocked: Typed<BlockedError> = { __typename: "BlockedError", message: "You blocked this user; unblock them first" };
      return blocked;
    }
    return unexpected(result, context);
  },

  acceptFriendRequest: async (_parent, { requestId }, context) => {
    if (!UUID.test(requestId)) return notFound(`No friend request ${requestId}`);
    const result = await context.coreApi.POST("/friends/requests/{id}/accept", {
      params: { header: BFF_CLIENT, path: { id: requestId } },
    });
    if (result.data) return changed(result.data.user, "FRIENDS", context);
    if (result.response.status === 404) return notFound(`No friend request ${requestId}`);
    if (result.response.status === 409) return conflict("That request was already accepted", "FRIENDS");
    return unexpected(result, context);
  },

  declineFriendRequest: async (_parent, { requestId }, context) => {
    const request = UUID.test(requestId) ? await pendingRequest(requestId, true, context) : undefined;
    if (!request) return notFound(`No friend request ${requestId}`);
    const result = await context.coreApi.POST("/friends/requests/{id}/decline", {
      params: { header: BFF_CLIENT, path: { id: requestId } },
    });
    if (result.response.ok) return changed(request.user, "NONE", context);
    if (result.response.status === 404) return notFound(`No friend request ${requestId}`);
    if (result.response.status === 409) return conflict("That request was already accepted", "FRIENDS");
    return unexpected(result, context);
  },

  cancelFriendRequest: async (_parent, { requestId }, context) => {
    const request = UUID.test(requestId) ? await pendingRequest(requestId, false, context) : undefined;
    if (!request) return notFound(`No friend request ${requestId}`);
    const result = await context.coreApi.DELETE("/friends/requests/{id}", {
      params: { header: BFF_CLIENT, path: { id: requestId } },
    });
    if (result.response.ok) return changed(request.user, "NONE", context);
    if (result.response.status === 404) return notFound(`No friend request ${requestId}`);
    if (result.response.status === 409) return conflict("That request was already accepted; remove the friend instead", "FRIENDS");
    return unexpected(result, context);
  },

  removeFriend: async (_parent, { userId }, context) => {
    if (!UUID.test(userId)) return notFound(`No user ${userId}`);
    const result = await context.coreApi.DELETE("/friends/{userId}", {
      params: { header: BFF_CLIENT, path: { userId } },
    });
    if (result.response.ok) return afterChange(userId, "NONE", context);
    if (result.response.status === 404) return notFound(`You are not friends with ${userId}`);
    return unexpected(result, context);
  },

  blockUser: async (_parent, { userId }, context) => {
    if (!UUID.test(userId)) return notFound(`No user ${userId}`);
    const result = await context.coreApi.POST("/blocks", { params: { header: BFF_CLIENT }, body: { user_id: userId } });
    if (result.response.ok) return afterChange(userId, "NONE", context);
    if (result.response.status === 404) return notFound(`No user ${userId}`);
    return unexpected(result, context);
  },

  unblockUser: async (_parent, { userId }, context) => {
    if (!UUID.test(userId)) return notFound(`No user ${userId}`);
    const result = await context.coreApi.DELETE("/blocks/{userId}", { params: { header: BFF_CLIENT, path: { userId } } });
    if (result.response.ok) return afterChange(userId, "NONE", context);
    if (result.response.status === 404) return notFound(`No user ${userId}`);
    return unexpected(result, context);
  },
};

/** Result unions: errors carry `__typename`; anything else is the changed object. */
function resolveResult<D extends string>(fallback: D) {
  return <T extends string>(value: object): T | D =>
    "__typename" in value && typeof value.__typename === "string" ? (value.__typename as T) : fallback;
}

export const resultTypes = {
  UpdateProfileResult: { __resolveType: resolveResult("Viewer")<"HandleTakenError" | "InvalidInputError"> },
  FriendshipResult: { __resolveType: resolveResult("User")<"NotFoundError" | "BlockedError" | "FriendshipConflictError"> },
  BlockResult: { __resolveType: resolveResult("User")<"NotFoundError"> },
};
