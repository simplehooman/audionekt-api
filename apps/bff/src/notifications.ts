import { connection, emptyConnection } from "./connection.ts";
import type { Context } from "./context.ts";
import { BFF_CLIENT, unwrap } from "./coreApi.ts";
import type { MutationResolvers, NotificationKind, NotificationResolvers, ViewerResolvers } from "./generated/graphql.ts";
import { UUID } from "./loaders.ts";
import type { NotificationModel, NotificationSubjectModel } from "./models.ts";
import { notFound, resolveResult, unexpected } from "./userErrors.ts";

/**
 * The user or show [notification] is about, through the batched loaders so the viewer's visibility
 * rules apply; null when the core API no longer shows it to the viewer.
 */
async function subject({ kind, summary }: NotificationModel, { loaders }: Context): Promise<NotificationSubjectModel | null> {
  switch (kind) {
    case "friend_requested":
    case "friend_accepted": {
      const user = summary.actor_id ? await loaders.user.load(summary.actor_id) : null;
      if (!user) return null;
      return kind === "friend_requested"
        ? { __typename: "FriendRequestNotification", from: user }
        : { __typename: "FriendAcceptedNotification", user };
    }
    case "show_reminder":
    case "show_cancelled":
    case "show_rescheduled": {
      const show = summary.show_id ? await loaders.show.load(summary.show_id) : null;
      if (!show) return null;
      if (kind === "show_reminder") return { __typename: "ShowReminderNotification", show };
      return { __typename: "ShowChangedNotification", show, change: kind === "show_cancelled" ? "CANCELLED" : "RESCHEDULED" };
    }
  }
}

export const notificationResolvers: { Notification: NotificationResolvers } = {
  Notification: {
    createdAt: ({ created_at }) => created_at,
    readAt: ({ read_at }) => read_at ?? null,
    kind: ({ kind }) => kind.toUpperCase() as NotificationKind,
    subject: (notification, _args, context) => subject(notification, context),
  },
};

export const notificationResultTypes = {
  NotificationSubject: {
    __resolveType: (value: NotificationSubjectModel) => value.__typename,
  },
  MarkNotificationReadResult: { __resolveType: resolveResult("Viewer")<"NotFoundError"> },
};

export const viewerNotificationFields: Pick<ViewerResolvers, "notifications" | "unreadNotificationCount"> = {
  notifications: async (_viewer, { first, after }, { coreApi, log }) => {
    if (first === 0) return emptyConnection<NotificationModel>();
    const query = { limit: first ?? 50, ...(after ? { cursor: after } : {}) };
    return connection(unwrap(await coreApi.GET("/me/notifications", { params: { query } }), log));
  },
  unreadNotificationCount: async (_viewer, _args, { coreApi, log }) =>
    unwrap(await coreApi.GET("/me/notifications/unread-count"), log).count,
};

/** The viewer after a notification mutation; their unread count is fetched fresh when selected. */
async function viewer(context: Context) {
  const me = await context.loaders.me();
  if (!me) throw new Error("signed out after a successful notification mutation");
  return me;
}

export const notificationMutations: MutationResolvers = {
  markNotificationRead: async (_parent, { id }, context) => {
    if (!UUID.test(id)) return notFound(`No notification ${id}`);
    const result = await context.coreApi.POST("/me/notifications/{id}/read", { params: { path: { id }, header: BFF_CLIENT } });
    if (result.response.status === 404) return notFound(`No notification ${id}`);
    if (result.response.status !== 204) return unexpected(result, context);
    return viewer(context);
  },
  markAllNotificationsRead: async (_parent, _args, context) => {
    const result = await context.coreApi.POST("/me/notifications/read-all", { params: { header: BFF_CLIENT } });
    if (result.response.status !== 204) return unexpected(result, context);
    return viewer(context);
  },
};
