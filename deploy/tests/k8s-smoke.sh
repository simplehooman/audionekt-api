#!/usr/bin/env bash
# Checks the deployed k3d stack through the Traefik ingress (`task k8s:test`).
set -euo pipefail
base=${K8S_BASE_URL:-http://audionekt.localhost}
host=${base#http://}
# Old curls don't resolve *.localhost themselves.
resolve=(--resolve "$host:80:127.0.0.1")
fail=0
ok() { echo "ok: $*"; }
bad() { echo "FAIL: $*" >&2; fail=1; }

body=$(curl -fsS "${resolve[@]}" "$base/graphql" -H 'content-type: application/json' \
  --data '{"query":"{ places(first: 1) { nodes { id name } } }"}') || body=""
if printf '%s' "$body" | grep -q '"places"' && ! printf '%s' "$body" | grep -q '"errors"'; then
  ok "/graphql answers a places query"
else
  bad "/graphql places query: $body"
fi

code=$(curl -s -o /dev/null -w '%{http_code}' "${resolve[@]}" "$base/auth/login/nope")
if [ "$code" = 404 ]; then ok "/auth reaches the core API through the BFF (404 for an unknown provider)"; else bad "/auth/login/nope: $code"; fi

code=$(curl -s -o /dev/null -w '%{http_code}' "${resolve[@]}" "$base/tiles/catalog")
if [ "$code" = 200 ]; then ok "/tiles serves Martin's catalog"; else bad "/tiles/catalog: $code"; fi

# The core API has no ingress: none of its own routes answer.
for path in /actuator/health /places /me /v3/api-docs /tiles/../actuator/health; do
  code=$(curl -s -o /dev/null -w '%{http_code}' "${resolve[@]}" "$base$path")
  if [ "$code" = 404 ]; then ok "core API $path unreachable (404)"; else bad "core API $path: $code"; fi
done

namespace=${K8S_NAMESPACE:-audionekt}
k() { kubectl -n "$namespace" "$@"; }

# Ingestion: a CronJob per source and no long-running pod.
cronjobs=$(k get cronjobs -l app=ingestion -o name | sort | tr '\n' ' ')
if [ "$cronjobs" = "cronjob.batch/ingestion-neighborhoods cronjob.batch/ingestion-osm cronjob.batch/ingestion-overture cronjob.batch/ingestion-ticketmaster " ]; then
  ok "four ingestion CronJobs"
else
  bad "ingestion CronJobs: $cronjobs"
fi

# Realtime: both replicas ready, and /ws routed to them (401 without a session).
ready=$(k get deploy realtime -o jsonpath='{.status.readyReplicas}')
if [ "$ready" = 2 ]; then ok "realtime has 2 ready replicas"; else bad "realtime ready replicas: ${ready:-0}"; fi
code=$(curl -s -o /dev/null -w '%{http_code}' "${resolve[@]}" -H 'Origin: http://localhost:3000' "$base/ws")
if [ "$code" = 401 ]; then ok "/ws reaches realtime (401 without a session)"; else bad "/ws without a session: $code"; fi

# Delivery through the ingress (P4-8 on k8s): recipient sockets until both replicas hold one
# (Redis PUBSUB NUMSUB user:<id> = 2, one subscription per instance), then a friend request
# must reach every socket. Skipped without AUTH_DEV_LOGIN.
REDIS_PASSWORD=$(grep -E '^REDIS_PASSWORD=' .env | cut -d= -f2-) \
BASE=$base node -e '
const http = require("node:http");
const crypto = require("node:crypto");
const { execFileSync } = require("node:child_process");
const base = new URL(process.env.BASE);
const target = { host: "127.0.0.1", port: base.port || 80 };
const origin = "http://localhost:3000";
const request = (method, path, headers, body) => new Promise((resolve, reject) => {
  const r = http.request({ ...target, method, path, headers: { host: base.host, ...headers } }, (res) => {
    let data = "";
    res.on("data", (c) => (data += c));
    res.on("end", () => resolve({ status: res.statusCode, headers: res.headers, body: data }));
  });
  r.on("error", reject);
  r.end(body);
});
const json = { "content-type": "application/json" };
const login = async (handle) => {
  const r = await request("POST", "/auth/dev-login", { ...json, "x-audionekt-client": "bff" }, JSON.stringify({ handle }));
  if (r.status === 404) return null;
  if (r.status !== 200) throw new Error("dev login " + r.status + " " + r.body);
  return (r.headers["set-cookie"] ?? []).map((c) => c.split(";")[0]).filter((c) => c.startsWith("AUDIONEKT_SESSION=")).join("; ");
};
const gql = async (cookie, query, variables) => JSON.parse((await request("POST", "/graphql", { ...json, cookie }, JSON.stringify({ query, variables }))).body);
// A minimal WebSocket client (text frames from the server; nothing sent), so this needs only Node.
const socket = (cookie) => new Promise((resolve, reject) => {
  const r = http.request({ ...target, path: "/ws", headers: { host: base.host, origin, cookie, connection: "Upgrade", upgrade: "websocket", "sec-websocket-version": "13", "sec-websocket-key": crypto.randomBytes(16).toString("base64") } });
  r.on("response", (res) => reject(new Error("ws handshake " + res.statusCode)));
  r.on("error", reject);
  r.on("upgrade", (_res, sock, head) => {
    const conn = { sock, messages: [], waiters: [] };
    let buf = Buffer.alloc(0);
    const read = (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      for (;;) {
        if (buf.length < 2) return;
        let len = buf[1] & 0x7f, off = 2;
        if (len === 126) { if (buf.length < 4) return; len = buf.readUInt16BE(2); off = 4; }
        else if (len === 127) { if (buf.length < 10) return; len = Number(buf.readBigUInt64BE(2)); off = 10; }
        if (buf.length < off + len) return;
        if ((buf[0] & 0x0f) === 1) conn.messages.push(JSON.parse(buf.subarray(off, off + len).toString()));
        buf = buf.subarray(off + len);
        conn.waiters.forEach((w) => w());
      }
    };
    sock.on("data", read);
    read(head);
    resolve(conn);
  });
  r.end();
});
const next = (conn, pred) => new Promise((resolve, reject) => {
  const timer = setTimeout(() => reject(new Error("no matching message within 10s")), 10000);
  const check = () => { const m = conn.messages.find(pred); if (m) { clearTimeout(timer); resolve(m); } };
  conn.waiters.push(check);
  check();
});
const subscribers = (id) => Number(execFileSync("docker", ["compose", "exec", "-T", "redis", "redis-cli", "--no-auth-warning", "-a", process.env.REDIS_PASSWORD, "PUBSUB", "NUMSUB", "user:" + id]).toString().trim().split("\n")[1]);
(async () => {
  const run = Date.now().toString(36);
  const sender = await login("k8s_a_" + run);
  if (sender === null) { console.log("skipped (AUTH_DEV_LOGIN is off)"); return; }
  const recipient = await login("k8s_b_" + run);
  const id = (await gql(recipient, "{ viewer { id } }")).data.viewer.id;
  const sockets = [];
  while (sockets.length < 8 && (sockets.length < 2 || subscribers(id) < 2)) {
    const s = await socket(recipient);
    await next(s, (m) => m.type === "hello");
    sockets.push(s);
  }
  if (subscribers(id) !== 2) throw new Error(sockets.length + " sockets, but " + subscribers(id) + " replica(s) hold one");
  const sent = Date.now();
  const pushed = Promise.all(sockets.map((s) => next(s, (m) => m.type === "notification")));
  const res = await gql(sender, "mutation ($id: ID!) { sendFriendRequest(userId: $id) { __typename } }", { id });
  if (res.errors) throw new Error(JSON.stringify(res.errors));
  const got = await pushed;
  sockets.forEach((s) => s.sock.destroy());
  if (got.some((m) => m.data?.kind !== "friend_requested" || m.id !== got[0].id)) throw new Error(JSON.stringify(got));
  console.log("friend request pushed to all " + sockets.length + " recipient sockets, on both replicas, in " + (Date.now() - sent) + " ms");
})().catch((e) => { console.error(e.message); process.exit(1); });
' && ok "realtime delivery through the ingress" || bad "realtime delivery through the ingress"

exit $fail
