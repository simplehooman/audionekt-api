import { BFF_CLIENT } from "./coreApi.ts";
import type { Context } from "./context.ts";
import type {
  BlockedError,
  FriendshipConflictError,
  FriendshipState,
  HandleTakenError,
  InvalidInputError,
  MutationResolvers,
} from "./generated/graphql.ts";
import { friendshipOf, UUID } from "./loaders.ts";
import type { FriendRequestModel, UserModel } from "./models.ts";
import { detail, invalidInput, notFound, resolveResult, unexpected, type Typed } from "./userErrors.ts";

function conflict(message: string, state: FriendshipState): Typed<FriendshipConflictError> {
  return { __typename: "FriendshipConflictError", message, state };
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

export const socialMutations: MutationResolvers = {
  updateProfile: async (_parent, { input }, context) => {
    // The core API takes the metro's id; GraphQL names metros by slug.
    let homeMetroId: string | null | undefined;
    if (input.homeMetro != null) {
      const metro = await context.coreApi.GET("/metros/{slug}", { params: { path: { slug: input.homeMetro } } });
      if (metro.response.status === 404) {
        const unknown: Typed<InvalidInputError> = { __typename: "InvalidInputError", message: `No metro ${input.homeMetro}`, field: "homeMetro" };
        return unknown;
      }
      if (!metro.data) return unexpected(metro, context);
      homeMetroId = metro.data.id;
    } else if ("homeMetro" in input) {
      homeMetroId = null;
    }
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
        // Explicit null clears the home metro; omitted leaves it.
        ...(homeMetroId !== undefined ? { home_metro_id: homeMetroId } : {}),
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
    if (result.response.status === 400) return invalidInput(result);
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

export const socialResultTypes = {
  UpdateProfileResult: { __resolveType: resolveResult("Viewer")<"HandleTakenError" | "InvalidInputError"> },
  FriendshipResult: { __resolveType: resolveResult("User")<"NotFoundError" | "BlockedError" | "FriendshipConflictError"> },
  BlockResult: { __resolveType: resolveResult("User")<"NotFoundError"> },
};
