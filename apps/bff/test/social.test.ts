import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import { FakeCoreApi, startBff, testConfig, type RecordedRequest, type RunningBff } from "./helpers.ts";

const core = new FakeCoreApi();
let bff: RunningBff;

const ME = "00000000-0000-4000-8000-000000000000";
const ALICE = "11111111-1111-4111-8111-111111111111";
const BOB = "22222222-2222-4222-8222-222222222222";
const CAROL = "33333333-3333-4333-8333-333333333333";
const DAVE = "44444444-4444-4444-8444-444444444444";
const REQ_FROM_BOB = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const REQ_TO_CAROL = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
const SESSION = { cookie: "AUDIONEKT_SESSION=s-me" };
const CHICAGO = { id: "00000000-0000-4000-8000-00000000c41c", slug: "chicago", name: "Chicago" };

const handles: Record<string, string> = { [ME]: "me", [ALICE]: "alice", [BOB]: "bob", [CAROL]: "carol", [DAVE]: "dave" };

function summary(id: string) {
  return { id, handle: handles[id] ?? "x", display_name: (handles[id] ?? "x").toUpperCase(), avatar_url: null };
}

function profile(id: string) {
  return { ...summary(id), bio: `${handles[id]}'s bio`, roles: ["dj"], genres: ["techno"], links: [] };
}

function me() {
  return { ...profile(ME), is_admin: false, created_at: "2030-01-01T00:00:00Z", features: { "diy-shows": false } };
}

/** Alice is a friend, Bob asked me, I asked Carol; Dave is nobody to me. */
function relationships() {
  core.routes.set("/me", (request) => (request.method === "GET" ? { status: 200, body: me() } : { status: 405 }));
  core.routes.set("/users", (request) => ({
    status: 200,
    body: { items: request.query.getAll("ids").flatMap((ids) => ids.split(",")).filter((id) => id in handles).map(profile) },
  }));
  core.routes.set("/friends", () => ({ status: 200, body: { items: [{ user: summary(ALICE), since: "2030-01-02T00:00:00Z" }] } }));
  core.routes.set("/friends/requests", (request) => {
    if (request.method === "POST") return { status: 405 };
    const incoming = request.query.get("direction") !== "outgoing";
    const item = incoming
      ? { id: REQ_FROM_BOB, user: summary(BOB), created_at: "2030-01-03T00:00:00Z" }
      : { id: REQ_TO_CAROL, user: summary(CAROL), created_at: "2030-01-04T00:00:00Z" };
    return { status: 200, body: { items: [item] } };
  });
}

function calls(path: string, method = "GET"): RecordedRequest[] {
  return core.requests.filter((request) => request.path === path && request.method === method);
}

beforeAll(async () => {
  const coreUrl = await core.start();
  bff = await startBff(testConfig({ coreApiUrl: coreUrl }));
});

afterAll(async () => {
  await bff.bff.stop();
  await core.stop();
});

afterEach(() => {
  core.routes.clear();
  core.requests.length = 0;
});

describe("User.friendship", () => {
  it("is batched: a list of users costs the same few calls however long it is", async () => {
    relationships();
    const { body } = await bff.graphql(
      `{ a: user(id: "${ALICE}") { friendship } b: user(id: "${BOB}") { friendship } c: user(id: "${CAROL}") { friendship }
         d: user(id: "${DAVE}") { friendship } self: user(id: "${ME}") { friendship } }`,
      undefined,
      SESSION,
    );
    expect(body.data).toEqual({
      a: { friendship: "FRIENDS" },
      b: { friendship: "REQUESTED_BY_THEM" },
      c: { friendship: "REQUESTED_BY_ME" },
      d: { friendship: "NONE" },
      self: { friendship: "NONE" },
    });
    // One batched profile lookup, plus friends and both request lists once each.
    expect(calls("/users")).toHaveLength(1);
    expect(calls("/friends")).toHaveLength(1);
    expect(calls("/friends/requests").map((request) => request.query.get("direction")).sort()).toEqual(["incoming", "outgoing"]);
    expect(calls("/friends")[0]?.query.get("limit")).toBe("200");
  });

  it("follows every page of the viewer's lists", async () => {
    relationships();
    core.routes.set("/friends", (request) =>
      request.query.get("cursor") === "p2"
        ? { status: 200, body: { items: [{ user: summary(DAVE), since: "2030-01-02T00:00:00Z" }] } }
        : { status: 200, body: { items: [{ user: summary(ALICE), since: "2030-01-02T00:00:00Z" }], next_cursor: "p2" } },
    );
    const { body } = await bff.graphql(`{ user(id: "${DAVE}") { friendship } }`, undefined, SESSION);
    expect(body.data).toEqual({ user: { friendship: "FRIENDS" } });
    expect(calls("/friends")).toHaveLength(2);
  });

  it("is null when signed out", async () => {
    relationships();
    for (const path of ["/friends", "/friends/requests"]) core.routes.set(path, () => ({ status: 401, body: { status: 401 } }));
    const { body } = await bff.graphql(`{ user(id: "${ALICE}") { handle friendship } }`);
    expect(body).toEqual({ data: { user: { handle: "alice", friendship: null } } });
  });
});

describe("Viewer connections", () => {
  it("lists friends, requests both ways and blocks", async () => {
    relationships();
    core.routes.set("/blocks", () => ({
      status: 200,
      body: { items: [{ user: summary(DAVE), created_at: "2030-01-05T00:00:00Z" }], next_cursor: "b2" },
    }));
    const { body } = await bff.graphql(
      `{ viewer {
          friends(first: 10) { nodes { since user { handle } } pageInfo { hasNextPage } }
          incomingRequests { nodes { id createdAt user { handle } } }
          outgoingRequests { nodes { id user { handle } } }
          blocks(first: 1, after: "b1") { nodes { blockedAt user { handle displayName } } pageInfo { endCursor hasNextPage } }
        } }`,
      undefined,
      SESSION,
    );
    expect(body.errors).toBeUndefined();
    expect(body.data?.viewer).toEqual({
      friends: { nodes: [{ since: "2030-01-02T00:00:00Z", user: { handle: "alice" } }], pageInfo: { hasNextPage: false } },
      incomingRequests: { nodes: [{ id: REQ_FROM_BOB, createdAt: "2030-01-03T00:00:00Z", user: { handle: "bob" } }] },
      outgoingRequests: { nodes: [{ id: REQ_TO_CAROL, user: { handle: "carol" } }] },
      blocks: {
        nodes: [{ blockedAt: "2030-01-05T00:00:00Z", user: { handle: "dave", displayName: "DAVE" } }],
        pageInfo: { endCursor: "b2", hasNextPage: true },
      },
    });
    expect(calls("/friends")[0]?.query.get("limit")).toBe("10");
    expect(calls("/blocks")[0]?.query.get("cursor")).toBe("b1");
    // Summary fields only: no profile lookups.
    expect(calls("/users")).toHaveLength(0);
  });

  it("fills in the rest of embedded users' profiles with one batched lookup per list", async () => {
    relationships();
    const { body } = await bff.graphql(
      "{ viewer { friends { nodes { user { bio roles genres friendship } } } incomingRequests { nodes { user { bio } } } } }",
      undefined,
      SESSION,
    );
    expect(body.data?.viewer).toEqual({
      friends: { nodes: [{ user: { bio: "alice's bio", roles: ["DJ"], genres: ["techno"], friendship: "FRIENDS" } }] },
      incomingRequests: { nodes: [{ user: { bio: "bob's bio" } }] },
    });
    expect(calls("/users").flatMap((request) => request.query.getAll("ids")).sort()).toEqual([ALICE, BOB]);
  });
});

const RESULT = `
  __typename
  ... on User { handle friendship }
  ... on UserError { message }`;

async function mutate(mutation: string) {
  const conflictState = mutation.startsWith("block") || mutation.startsWith("unblock") ? "" : "... on FriendshipConflictError { state }";
  const { body } = await bff.graphql(`mutation { result: ${mutation} { ${RESULT} ${conflictState} } }`, undefined, SESSION);
  expect(body.errors).toBeUndefined();
  return body.data?.result as Record<string, unknown>;
}

describe("homeMetro", () => {
  const METRO = { ...CHICAGO, timezone: "America/Chicago", center: { lat: 41.88, lng: -87.63 } };

  it("resolves the home metros of every listed user with one metro lookup", async () => {
    relationships();
    core.routes.set("/me", () => ({ status: 200, body: { ...me(), home_metro_id: CHICAGO.id } }));
    core.routes.set("/users", (request) => ({
      status: 200,
      body: {
        items: request.query
          .getAll("ids")
          .filter((id) => id in handles)
          .map((id) => ({ ...profile(id), home_metro_id: id === DAVE ? null : CHICAGO.id })),
      },
    }));
    core.routes.set("/metros", () => ({ status: 200, body: { items: [METRO] } }));
    const { body } = await bff.graphql(
      `{ viewer { homeMetro { slug name } friends { nodes { user { homeMetro { slug } } } } }
         alice: user(id: "${ALICE}") { homeMetro { slug } } dave: user(id: "${DAVE}") { homeMetro { slug } } }`,
      undefined,
      SESSION,
    );
    expect(body.errors).toBeUndefined();
    expect(body.data).toEqual({
      viewer: { homeMetro: { slug: "chicago", name: "Chicago" }, friends: { nodes: [{ user: { homeMetro: { slug: "chicago" } } }] } },
      alice: { homeMetro: { slug: "chicago" } },
      dave: { homeMetro: null },
    });
    expect(calls("/metros")).toHaveLength(1);
    expect(calls("/metros")[0]?.query.getAll("ids")).toEqual([CHICAGO.id]);
  });

  it("is null for a metro the core API no longer knows", async () => {
    core.routes.set("/me", () => ({ status: 200, body: { ...me(), home_metro_id: "99999999-9999-4999-8999-999999999999" } }));
    core.routes.set("/metros", () => ({ status: 200, body: { items: [] } }));
    const { body } = await bff.graphql("{ viewer { homeMetro { slug } } }", undefined, SESSION);
    expect(body).toEqual({ data: { viewer: { homeMetro: null } } });
  });
});

describe("updateProfile", () => {
  const UPDATE = `
    __typename
    ... on Viewer { handle displayName bio roles }
    ... on HandleTakenError { message handle }
    ... on InvalidInputError { message field }`;

  it("sends only the given fields and returns the viewer", async () => {
    core.routes.set("/me", () => ({ status: 200, body: { ...me(), handle: "newme", bio: null, roles: ["dj", "producer"] } }));
    const { body } = await bff.graphql(
      `mutation { updateProfile(input: { handle: "newme", bio: null, roles: [DJ, PRODUCER], displayName: null }) { ${UPDATE} } }`,
      undefined,
      SESSION,
    );
    expect(body.data?.updateProfile).toEqual({ __typename: "Viewer", handle: "newme", displayName: "ME", bio: null, roles: ["DJ", "PRODUCER"] });
    const [request] = calls("/me", "PATCH");
    expect(JSON.parse(request?.body ?? "")).toEqual({ handle: "newme", bio: null, roles: ["dj", "producer"] });
    expect(request?.headers["x-audionekt-client"]).toBe("bff");
    expect(request?.headers.cookie).toBe("AUDIONEKT_SESSION=s-me");
  });

  it("maps a taken handle and invalid fields to typed errors", async () => {
    core.routes.set("/me", () => ({ status: 409, body: { status: 409, detail: "handle 'bob' is already in use" } }));
    let { body } = await bff.graphql(`mutation { updateProfile(input: { handle: "bob" }) { ${UPDATE} } }`, undefined, SESSION);
    expect(body.data?.updateProfile).toEqual({
      __typename: "HandleTakenError",
      message: "handle 'bob' is already in use",
      handle: "bob",
    });

    core.routes.set("/me", () => ({
      status: 400,
      body: { status: 400, title: "Invalid field", detail: "display name must be 1 to 50 characters", field: "display_name" },
    }));
    ({ body } = await bff.graphql(`mutation { updateProfile(input: { displayName: "" }) { ${UPDATE} } }`, undefined, SESSION));
    expect(body.data?.updateProfile).toEqual({
      __typename: "InvalidInputError",
      message: "display name must be 1 to 50 characters",
      field: "displayName",
    });
  });

  it("sets the home metro by slug and clears it with null", async () => {
    core.routes.set("/metros/chicago", () => ({ status: 200, body: { ...CHICAGO, timezone: "America/Chicago", center: { lat: 41.88, lng: -87.63 } } }));
    core.routes.set("/metros", () => ({ status: 200, body: { items: [{ ...CHICAGO, timezone: "America/Chicago", center: { lat: 41.88, lng: -87.63 } }] } }));
    core.routes.set("/me", () => ({ status: 200, body: { ...me(), home_metro_id: CHICAGO.id } }));
    let { body } = await bff.graphql(
      `mutation { updateProfile(input: { homeMetro: "chicago" }) { ... on Viewer { homeMetro { slug } } } }`,
      undefined,
      SESSION,
    );
    expect(body.data?.updateProfile).toEqual({ homeMetro: { slug: "chicago" } });
    expect(JSON.parse(calls("/me", "PATCH")[0]?.body ?? "")).toEqual({ home_metro_id: CHICAGO.id });

    core.routes.set("/me", () => ({ status: 200, body: { ...me(), home_metro_id: null } }));
    ({ body } = await bff.graphql(`mutation { updateProfile(input: { homeMetro: null }) { ... on Viewer { homeMetro { slug } } } }`, undefined, SESSION));
    expect(body.data?.updateProfile).toEqual({ homeMetro: null });
    expect(JSON.parse(calls("/me", "PATCH")[1]?.body ?? "")).toEqual({ home_metro_id: null });
  });

  it("rejects an unknown home metro without changing the profile", async () => {
    core.routes.set("/metros/atlantis", () => ({ status: 404, body: { status: 404 } }));
    const { body } = await bff.graphql(`mutation { updateProfile(input: { homeMetro: "atlantis" }) { ${UPDATE} } }`, undefined, SESSION);
    expect(body.data?.updateProfile).toEqual({ __typename: "InvalidInputError", message: "No metro atlantis", field: "homeMetro" });
    expect(calls("/me", "PATCH")).toEqual([]);
  });

  it("keeps unexpected failures as top-level errors", async () => {
    core.routes.set("/me", () => ({ status: 401, body: { status: 401 } }));
    let { body } = await bff.graphql(`mutation { updateProfile(input: { bio: "hi" }) { __typename } }`);
    expect(body.errors?.[0]?.extensions?.code).toBe("UNAUTHENTICATED");
    core.routes.set("/me", () => ({ status: 500, body: { status: 500 } }));
    ({ body } = await bff.graphql(`mutation { updateProfile(input: { bio: "hi" }) { __typename } }`, undefined, SESSION));
    expect(body.errors?.[0]?.extensions?.code).toBe("INTERNAL_SERVER_ERROR");
  });
});

describe("friend requests", () => {
  it("sendFriendRequest returns the user with the new state, without refetching relationships", async () => {
    relationships();
    core.routes.set("/friends/requests", (request) =>
      request.method === "POST"
        ? { status: 201, body: { id: "r1", status: "requested", user: summary(DAVE), created_at: "2030-01-01T00:00:00Z" } }
        : { status: 500 },
    );
    expect(await mutate(`sendFriendRequest(userId: "${DAVE}")`)).toEqual({ __typename: "User", handle: "dave", friendship: "REQUESTED_BY_ME" });
    expect(JSON.parse(calls("/friends/requests", "POST")[0]?.body ?? "")).toEqual({ user_id: DAVE });
    expect(calls("/friends")).toHaveLength(0);
  });

  it("sendFriendRequest to someone who already asked accepts theirs", async () => {
    core.routes.set("/friends/requests", () => ({
      status: 200,
      body: { id: REQ_FROM_BOB, status: "accepted", user: summary(BOB), created_at: "2030-01-01T00:00:00Z" },
    }));
    expect(await mutate(`sendFriendRequest(userId: "${BOB}")`)).toMatchObject({ handle: "bob", friendship: "FRIENDS" });
  });

  it("sendFriendRequest maps 404 and 409 to typed errors", async () => {
    relationships();
    const post = (status: number) => (request: RecordedRequest) =>
      request.method === "POST"
        ? { status, body: { status } }
        : {
            status: 200,
            body: { items: request.query.get("direction") === "outgoing" ? [{ id: REQ_TO_CAROL, user: summary(CAROL), created_at: "2030-01-01T00:00:00Z" }] : [] },
          };
    core.routes.set("/friends/requests", post(404));
    expect(await mutate(`sendFriendRequest(userId: "${DAVE}")`)).toEqual({ __typename: "NotFoundError", message: `No user ${DAVE}` });

    core.routes.set("/friends/requests", post(409));
    expect(await mutate(`sendFriendRequest(userId: "${ALICE}")`)).toEqual({
      __typename: "FriendshipConflictError",
      message: "You are already friends",
      state: "FRIENDS",
    });
    expect(await mutate(`sendFriendRequest(userId: "${CAROL}")`)).toMatchObject({
      __typename: "FriendshipConflictError",
      state: "REQUESTED_BY_ME",
    });
    expect(await mutate(`sendFriendRequest(userId: "${DAVE}")`)).toEqual({
      __typename: "BlockedError",
      message: "You blocked this user; unblock them first",
    });
  });

  it("rejects a malformed id without calling the core API", async () => {
    expect(await mutate(`sendFriendRequest(userId: "nope")`)).toMatchObject({ __typename: "NotFoundError" });
    expect(await mutate(`acceptFriendRequest(requestId: "nope")`)).toMatchObject({ __typename: "NotFoundError" });
    expect(await mutate(`blockUser(userId: "nope")`)).toMatchObject({ __typename: "NotFoundError" });
    expect(core.requests).toHaveLength(0);
  });

  it("acceptFriendRequest makes friends; 404 and 409 are typed errors", async () => {
    core.routes.set(`/friends/requests/${REQ_FROM_BOB}/accept`, () => ({
      status: 200,
      body: { id: REQ_FROM_BOB, status: "accepted", user: summary(BOB), created_at: "2030-01-01T00:00:00Z", accepted_at: "2030-01-02T00:00:00Z" },
    }));
    expect(await mutate(`acceptFriendRequest(requestId: "${REQ_FROM_BOB}")`)).toMatchObject({ handle: "bob", friendship: "FRIENDS" });

    core.routes.set(`/friends/requests/${REQ_FROM_BOB}/accept`, () => ({ status: 404, body: { status: 404 } }));
    expect(await mutate(`acceptFriendRequest(requestId: "${REQ_FROM_BOB}")`)).toMatchObject({ __typename: "NotFoundError" });
    core.routes.set(`/friends/requests/${REQ_FROM_BOB}/accept`, () => ({ status: 409, body: { status: 409 } }));
    expect(await mutate(`acceptFriendRequest(requestId: "${REQ_FROM_BOB}")`)).toMatchObject({
      __typename: "FriendshipConflictError",
      state: "FRIENDS",
    });
  });

  it("declineFriendRequest only touches a request the viewer received", async () => {
    relationships();
    core.routes.set(`/friends/requests/${REQ_FROM_BOB}/decline`, () => ({ status: 204 }));
    expect(await mutate(`declineFriendRequest(requestId: "${REQ_FROM_BOB}")`)).toEqual({ __typename: "User", handle: "bob", friendship: "NONE" });
    expect(calls(`/friends/requests/${REQ_FROM_BOB}/decline`, "POST")).toHaveLength(1);

    // The viewer sent this one, so there's nothing to decline.
    expect(await mutate(`declineFriendRequest(requestId: "${REQ_TO_CAROL}")`)).toMatchObject({ __typename: "NotFoundError" });
    expect(calls(`/friends/requests/${REQ_TO_CAROL}/decline`, "POST")).toHaveLength(0);
  });

  it("cancelFriendRequest withdraws a request the viewer sent", async () => {
    relationships();
    core.routes.set(`/friends/requests/${REQ_TO_CAROL}`, () => ({ status: 204 }));
    expect(await mutate(`cancelFriendRequest(requestId: "${REQ_TO_CAROL}")`)).toEqual({ __typename: "User", handle: "carol", friendship: "NONE" });
    expect(calls(`/friends/requests/${REQ_TO_CAROL}`, "DELETE")).toHaveLength(1);

    core.routes.set(`/friends/requests/${REQ_TO_CAROL}`, () => ({ status: 409, body: { status: 409 } }));
    expect(await mutate(`cancelFriendRequest(requestId: "${REQ_TO_CAROL}")`)).toMatchObject({
      __typename: "FriendshipConflictError",
      state: "FRIENDS",
    });
    expect(await mutate(`cancelFriendRequest(requestId: "${REQ_FROM_BOB}")`)).toMatchObject({ __typename: "NotFoundError" });
  });

  it("removeFriend unfriends; 404 when not friends", async () => {
    relationships();
    core.routes.set(`/friends/${ALICE}`, () => ({ status: 204 }));
    expect(await mutate(`removeFriend(userId: "${ALICE}")`)).toEqual({ __typename: "User", handle: "alice", friendship: "NONE" });
    expect(calls(`/friends/${ALICE}`, "DELETE")).toHaveLength(1);
    expect(await mutate(`removeFriend(userId: "${DAVE}")`)).toEqual({ __typename: "NotFoundError", message: `You are not friends with ${DAVE}` });
  });
});

describe("blocks", () => {
  it("blockUser and unblockUser return the user", async () => {
    relationships();
    core.routes.set("/blocks", () => ({ status: 204 }));
    core.routes.set(`/blocks/${ALICE}`, () => ({ status: 204 }));
    expect(await mutate(`blockUser(userId: "${ALICE}")`)).toEqual({ __typename: "User", handle: "alice", friendship: "NONE" });
    expect(JSON.parse(calls("/blocks", "POST")[0]?.body ?? "")).toEqual({ user_id: ALICE });
    expect(await mutate(`unblockUser(userId: "${ALICE}")`)).toEqual({ __typename: "User", handle: "alice", friendship: "NONE" });
    expect(calls(`/blocks/${ALICE}`, "DELETE")).toHaveLength(1);
  });

  it("blockUser on an unknown user is NotFoundError", async () => {
    core.routes.set("/blocks", () => ({ status: 404, body: { status: 404 } }));
    expect(await mutate(`blockUser(userId: "${DAVE}")`)).toEqual({ __typename: "NotFoundError", message: `No user ${DAVE}` });
  });
});
