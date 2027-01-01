import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { components } from "../src/generated/core-api.ts";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

type Schemas = components["schemas"];

const core = new FakeCoreApi();
let bff: RunningBff;

const ME = "00000000-0000-4000-8000-000000000000";
const ALICE = "11111111-1111-4111-8111-111111111111";
const BOB = "22222222-2222-4222-8222-222222222222";
const HIDDEN_USER = "99999999-9999-4999-8999-999999999999";
const SHOW = "00000000-0000-4000-8000-0000000000a1";
const HIDDEN_SHOW = "00000000-0000-4000-8000-0000000000a9";
const SESSION = { cookie: "AUDIONEKT_SESSION=s-me" };
const POINT = { lat: 41.9, lng: -87.7 };

const handles: Record<string, string> = { [ME]: "me", [ALICE]: "alice", [BOB]: "bob" };

function profile(id: string): Schemas["PublicProfile"] {
  const handle = handles[id] ?? "x";
  return { id, handle, display_name: handle.toUpperCase(), avatar_url: null, bio: null, roles: [], genres: [], links: [] };
}

function me(): Schemas["MeResponse"] {
  return { ...profile(ME), is_admin: false, created_at: "2030-01-01T00:00:00Z", features: { "diy-shows": false } };
}

function show(id: string): Schemas["Show"] {
  return {
    id,
    name: `Show ${id.slice(-2)}`,
    description: null,
    starts_at: "2030-02-01T20:00:00-06:00",
    ends_at: null,
    local_date: "2030-02-01",
    timezone: "America/Chicago",
    time_tba: false,
    status: "scheduled",
    genre: "techno",
    sub_genre: null,
    performers: [],
    ticket_url: null,
    image_url: null,
    host_user_id: null,
    venue: null,
    location: POINT,
    location_precision: "exact",
    is_verified_venue_show: false,
  };
}

let sequence = 0;

function notification(
  kind: Schemas["Notification"]["kind"],
  summary: Schemas["NotificationSummary"],
  readAt: string | null = null,
): Schemas["Notification"] {
  sequence += 1;
  const id = `00000000-0000-4000-8000-${String(sequence).padStart(12, "0")}`;
  return { id, kind, summary, created_at: "2030-01-10T12:00:00Z", read_at: readAt };
}

const fromAlice = () => notification("friend_requested", { actor_id: ALICE, actor_handle: "alice" });
const acceptedByBob = () => notification("friend_accepted", { actor_id: BOB, actor_handle: "bob" }, "2030-01-11T00:00:00Z");
const reminder = () => notification("show_reminder", { show_id: SHOW, show_name: "Show a1" });
const cancelled = () => notification("show_cancelled", { show_id: SHOW, show_name: "Show a1" });
const rescheduled = () => notification("show_rescheduled", { show_id: SHOW, show_name: "Show a1" });

/** The core API with [items] as the viewer's notifications; HIDDEN_USER and HIDDEN_SHOW are invisible to the viewer. */
function stack(items: Schemas["Notification"][], { nextCursor = null as string | null, unread = 3 } = {}) {
  let count = unread;
  core.routes.set("/me", () => ({ status: 200, body: me() }));
  core.routes.set("/me/notifications", () => ({ status: 200, body: { items, next_cursor: nextCursor } }));
  core.routes.set("/me/notifications/unread-count", () => ({ status: 200, body: { count } }));
  core.routes.set("/me/notifications/read-all", (request) => {
    if (request.method !== "POST") return { status: 405 };
    count = 0;
    return { status: 204 };
  });
  for (const item of items) {
    core.routes.set(`/me/notifications/${item.id}/read`, () => {
      count = Math.max(0, count - 1);
      return { status: 204 };
    });
  }
  const ids = (request: RecordedRequest) => request.query.getAll("ids").flatMap((value) => value.split(","));
  core.routes.set("/users", (request) => ({ status: 200, body: { items: ids(request).filter((id) => id in handles).map(profile) } }));
  core.routes.set("/shows", (request) => ({ status: 200, body: { items: ids(request).filter((id) => id === SHOW).map(show) } }));
}

function calls(path: string, method = "GET"): RecordedRequest[] {
  return core.requests.filter((request) => request.path === path && request.method === method);
}

const NOTIFICATIONS = `query($first: Int, $after: String) {
  viewer {
    unreadNotificationCount
    notifications(first: $first, after: $after) {
      nodes {
        id kind createdAt readAt
        subject {
          __typename
          ... on FriendRequestNotification { from { id handle } }
          ... on FriendAcceptedNotification { user { id handle } }
          ... on ShowReminderNotification { show { id name } }
          ... on ShowChangedNotification { show { id name } change }
        }
      }
      pageInfo { endCursor hasNextPage }
    }
  }
}`;

beforeAll(async () => {
  const coreUrl = await core.start();
  bff = await startBff(testConfig({ coreApiUrl: coreUrl, realtimePublicUrl: "wss://audionekt.example/ws" }));
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

afterEach(() => {
  core.routes.clear();
  core.requests.length = 0;
});

describe("Viewer.notifications", () => {
  it("resolves each kind's subject", async () => {
    const items = [fromAlice(), acceptedByBob(), reminder(), cancelled(), rescheduled()];
    stack(items, { nextCursor: "next" });
    const { body } = await bff.graphql(NOTIFICATIONS, { first: 5 }, SESSION);
    expect(body.errors).toBeUndefined();
    const viewer = body.data?.viewer as { unreadNotificationCount: number; notifications: { nodes: unknown[]; pageInfo: unknown } };
    expect(viewer.unreadNotificationCount).toBe(3);
    expect(viewer.notifications.pageInfo).toEqual({ endCursor: "next", hasNextPage: true });
    const showSubject = { show: { id: SHOW, name: "Show a1" } };
    expect(viewer.notifications.nodes).toEqual([
      { id: items[0]!.id, kind: "FRIEND_REQUESTED", createdAt: "2030-01-10T12:00:00Z", readAt: null,
        subject: { __typename: "FriendRequestNotification", from: { id: ALICE, handle: "alice" } } },
      { id: items[1]!.id, kind: "FRIEND_ACCEPTED", createdAt: "2030-01-10T12:00:00Z", readAt: "2030-01-11T00:00:00Z",
        subject: { __typename: "FriendAcceptedNotification", user: { id: BOB, handle: "bob" } } },
      { id: items[2]!.id, kind: "SHOW_REMINDER", createdAt: "2030-01-10T12:00:00Z", readAt: null,
        subject: { __typename: "ShowReminderNotification", ...showSubject } },
      { id: items[3]!.id, kind: "SHOW_CANCELLED", createdAt: "2030-01-10T12:00:00Z", readAt: null,
        subject: { __typename: "ShowChangedNotification", ...showSubject, change: "CANCELLED" } },
      { id: items[4]!.id, kind: "SHOW_RESCHEDULED", createdAt: "2030-01-10T12:00:00Z", readAt: null,
        subject: { __typename: "ShowChangedNotification", ...showSubject, change: "RESCHEDULED" } },
    ]);
    expect(calls("/me/notifications")[0]!.query.get("limit")).toBe("5");
  });

  it("batches subjects: 50 notifications cost one call each for the list, users and shows", async () => {
    const makers = [fromAlice, acceptedByBob, reminder, cancelled, rescheduled];
    stack(Array.from({ length: 50 }, (_, i) => makers[i % makers.length]!()));
    const { body } = await bff.graphql(NOTIFICATIONS, { first: 50 }, SESSION);
    expect(body.errors).toBeUndefined();
    const nodes = (body.data?.viewer as { notifications: { nodes: { subject: unknown }[] } }).notifications.nodes;
    expect(nodes).toHaveLength(50);
    expect(nodes.every((node) => node.subject !== null)).toBe(true);
    expect(calls("/me/notifications")).toHaveLength(1);
    expect(calls("/users")).toHaveLength(1);
    expect(calls("/shows")).toHaveLength(1);
    expect(calls("/me/notifications/unread-count")).toHaveLength(1);
  });

  it("resolves a subject the viewer can no longer see to null", async () => {
    stack([
      notification("friend_requested", { actor_id: HIDDEN_USER, actor_handle: "gone" }),
      notification("show_reminder", { show_id: HIDDEN_SHOW, show_name: "Hidden" }),
      notification("friend_accepted", {}),
      notification("show_cancelled", {}),
    ]);
    const { body } = await bff.graphql(NOTIFICATIONS, {}, SESSION);
    expect(body.errors).toBeUndefined();
    const nodes = (body.data?.viewer as { notifications: { nodes: { kind: string; subject: unknown }[] } }).notifications.nodes;
    expect(nodes.map((node) => [node.kind, node.subject])).toEqual([
      ["FRIEND_REQUESTED", null],
      ["SHOW_REMINDER", null],
      ["FRIEND_ACCEPTED", null],
      ["SHOW_CANCELLED", null],
    ]);
  });

  it("pages with the core API's cursor, and first: 0 asks for nothing", async () => {
    stack([fromAlice()]);
    await bff.graphql(NOTIFICATIONS, { first: 10, after: "c1" }, SESSION);
    expect(calls("/me/notifications")[0]!.query.get("cursor")).toBe("c1");
    core.requests.length = 0;
    const { body } = await bff.graphql(NOTIFICATIONS, { first: 0 }, SESSION);
    expect((body.data?.viewer as { notifications: unknown }).notifications).toEqual({
      nodes: [],
      pageInfo: { endCursor: null, hasNextPage: false },
    });
    expect(calls("/me/notifications")).toHaveLength(0);
  });
});

describe("notification mutations", () => {
  it("markAllNotificationsRead marks everything read; the unread count drops", async () => {
    stack([fromAlice(), reminder()], { unread: 2 });
    const { body } = await bff.graphql("mutation { markAllNotificationsRead { id unreadNotificationCount } }", undefined, SESSION);
    expect(body.errors).toBeUndefined();
    expect(body.data).toEqual({ markAllNotificationsRead: { id: ME, unreadNotificationCount: 0 } });
    const [call] = calls("/me/notifications/read-all", "POST");
    expect(call?.headers["x-audionekt-client"]).toBe("bff");
  });

  it("markNotificationRead marks one read and returns the viewer", async () => {
    const item = fromAlice();
    stack([item], { unread: 2 });
    const { body } = await bff.graphql(
      `mutation($id: ID!) { markNotificationRead(id: $id) { __typename ... on Viewer { unreadNotificationCount } } }`,
      { id: item.id },
      SESSION,
    );
    expect(body.data).toEqual({ markNotificationRead: { __typename: "Viewer", unreadNotificationCount: 1 } });
    expect(calls(`/me/notifications/${item.id}/read`, "POST")[0]?.headers["x-audionekt-client"]).toBe("bff");
  });

  it("markNotificationRead on an unknown or malformed id is NotFoundError", async () => {
    stack([]);
    const mutation = `mutation($id: ID!) { markNotificationRead(id: $id) { __typename ... on NotFoundError { message } } }`;
    const unknown = "00000000-0000-4000-8000-0000000000ff";
    const { body } = await bff.graphql(mutation, { id: unknown }, SESSION);
    expect(body.data).toEqual({ markNotificationRead: { __typename: "NotFoundError", message: `No notification ${unknown}` } });
    core.requests.length = 0;
    const malformed = await bff.graphql(mutation, { id: "nope" }, SESSION);
    expect(malformed.body.data).toEqual({ markNotificationRead: { __typename: "NotFoundError", message: "No notification nope" } });
    expect(core.requests).toHaveLength(0);
  });

  it("signed out, the mutations are a top-level UNAUTHENTICATED error", async () => {
    core.routes.set("/me/notifications/read-all", () => ({ status: 401, body: { status: 401, title: "Unauthorized" } }));
    const { body } = await bff.graphql("mutation { markAllNotificationsRead { id } }");
    expect(body.data).toBeNull();
    expect(body.errors?.[0]?.extensions?.code).toBe("UNAUTHENTICATED");
  });
});

describe("clientConfig", () => {
  it("serves REALTIME_PUBLIC_URL as realtimeUrl", async () => {
    const { body } = await bff.graphql("{ clientConfig { realtimeUrl } }");
    expect(body.data).toEqual({ clientConfig: { realtimeUrl: "wss://audionekt.example/ws" } });
  });
});
