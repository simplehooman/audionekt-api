#!/usr/bin/env bash
# Smoke test for the local data stack. Run after `task up`.
set -euo pipefail
cd "$(dirname "$0")/../.."

fail() { echo "FAIL: $*" >&2; exit 1; }

for svc in postgres rabbitmq redis core-api ingestion bff martin realtime; do
  id=$(docker compose ps -q "$svc")
  [[ -n "$id" ]] || fail "$svc is not running"
  health=$(docker inspect -f '{{.State.Health.Status}}' "$id")
  [[ "$health" == "healthy" ]] || fail "$svc is $health"
  arch=$(docker image inspect -f '{{.Architecture}}' "$(docker inspect -f '{{.Image}}' "$id")")
  [[ "$arch" == "$(docker version -f '{{.Server.Arch}}')" ]] || fail "$svc image is $arch, host is not (emulated)"
  echo "ok: $svc healthy ($arch)"
done

postgis=$(docker compose exec -T postgres sh -c 'psql -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tAc "SELECT PostGIS_Version();"')
[[ -n "$postgis" ]] || fail "PostGIS_Version() returned nothing"
echo "ok: PostGIS $postgis"

docker compose exec -T rabbitmq rabbitmq-diagnostics -q ping >/dev/null || fail "rabbitmq ping"
docker compose exec -T rabbitmq rabbitmq-plugins -q is_enabled rabbitmq_management >/dev/null || fail "management plugin disabled"
echo "ok: RabbitMQ with management UI"

[[ "$(docker compose exec -T redis redis-cli ping)" == "PONG" ]] || fail "redis ping"
echo "ok: Redis"

health=$(docker compose exec -T core-api curl -fsS http://127.0.0.1:8080/actuator/health)
grep -q '"db":{"status":"UP"}' <<<"$health" || fail "core-api db health: $health"
grep -q '"status":"UP"}$' <<<"$health" || fail "core-api health: $health"
echo "ok: core-api /actuator/health UP with db UP"

bff() { docker compose exec -T bff node -e "$1"; }
bff "fetch('http://127.0.0.1:4000/healthz').then(async (r) => { const b = await r.text(); if (!r.ok || JSON.parse(b).status !== 'ok') { console.error(b); process.exit(1); } })" \
  || fail "bff /healthz"
typename=$(bff "fetch('http://127.0.0.1:4000/graphql', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ query: '{ __typename }' }) }).then((r) => r.text()).then(console.log)")
[[ "$typename" == '{"data":{"__typename":"Query"}}' ]] || fail "bff /graphql: $typename"
echo "ok: bff /healthz ok and /graphql answers"
# The BFF against the real core API: seeded Logan Square record stores, with their sources.
places=$(bff "fetch('http://127.0.0.1:4000/graphql', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ query: '{ places(area: {neighborhood: {slug: \"logan-square\"}}, categories: [RECORD_STORE]) { nodes { name category sources { source } } } }' }) }).then((r) => r.json()).then((b) => { const n = b.data?.places?.nodes ?? []; if (b.errors || n.length === 0 || n.some((p) => p.category !== 'RECORD_STORE' || p.sources.length === 0)) { console.error(JSON.stringify(b)); process.exit(1); } console.log(n.map((p) => p.name).join(', ')); })") \
  || fail "bff places in logan-square"
echo "ok: bff lists Logan Square record stores: $places"
# Shows within 5 km of the Loop with their venues, and venues with their batched shows.
shows=$(bff "fetch('http://127.0.0.1:4000/graphql', { method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ query: '{ shows(area: {near: {point: {lat: 41.8781, lng: -87.6298}, radiusM: 5000}}) { nodes { name startsAt venue { name address { line1 } } } } venues(hasUpcomingShows: true) { nodes { shows { nodes { name } } } } }' }) }).then((r) => r.json()).then((b) => { const s = b.data?.shows?.nodes ?? []; const v = b.data?.venues?.nodes ?? []; if (b.errors || s.length === 0 || s.some((x) => !x.venue.name) || v.length === 0 || v.some((x) => x.shows.nodes.length === 0)) { console.error(JSON.stringify(b)); process.exit(1); } console.log(s.length + ' shows near the Loop, ' + v.length + ' venues with shows'); })") \
  || fail "bff shows and venues"
echo "ok: bff: $shows"
# Sign-in through the BFF: dev login via the /auth proxy, then viewer with the session cookie.
# Needs AUTH_DEV_LOGIN=true in .env (CI sets it); skipped otherwise.
viewer=$(bff "(async () => {
  const base = 'http://127.0.0.1:4000';
  const login = await fetch(base + '/auth/dev-login', { method: 'POST', headers: { 'content-type': 'application/json', 'x-audionekt-client': 'bff' }, body: JSON.stringify({ handle: 'smoke' }) });
  if (login.status === 404) { console.log('skipped (AUTH_DEV_LOGIN is off)'); return; }
  if (!login.ok) { console.error('dev login', login.status, await login.text()); process.exit(1); }
  const cookie = login.headers.getSetCookie().map((c) => c.split(';')[0]).filter((c) => c.startsWith('AUDIONEKT_SESSION=')).join('; ');
  if (!cookie) { console.error('dev login set no session cookie'); process.exit(1); }
  const viewer = (headers) => fetch(base + '/graphql', { method: 'POST', headers: { 'content-type': 'application/json', ...headers }, body: JSON.stringify({ query: '{ viewer { handle features { diyShows } } }' }) }).then((r) => r.json());
  const signedIn = await viewer({ cookie });
  const signedOut = await viewer({});
  if (signedIn.errors || signedIn.data?.viewer?.handle !== 'smoke' || signedOut.errors || signedOut.data?.viewer !== null) { console.error(JSON.stringify({ signedIn, signedOut })); process.exit(1); }
  console.log('viewer is @' + signedIn.data.viewer.handle + ' signed in, null signed out');
})()") || fail "bff dev login and viewer"
echo "ok: bff sign-in: $viewer"

# Realtime delivery (P4-8): a friend request from one dev user reaches the other's WebSocket
# (core API -> RabbitMQ -> realtime -> Redis -> socket). Fresh handles each run, so no
# leftover friendship suppresses the notification. Skipped without AUTH_DEV_LOGIN.
ws_origin=$(grep -E '^REALTIME_ALLOWED_ORIGINS=' .env | cut -d= -f2- | cut -d, -f1)
delivery=$(docker compose exec -T -e WS_ORIGIN="${ws_origin:-http://localhost:3000}" bff node -e "(async () => {
  const base = 'http://127.0.0.1:4000';
  const login = async (handle) => {
    const r = await fetch(base + '/auth/dev-login', { method: 'POST', headers: { 'content-type': 'application/json', 'x-audionekt-client': 'bff' }, body: JSON.stringify({ handle }) });
    if (r.status === 404) return null;
    if (!r.ok) throw new Error('dev login ' + r.status + ' ' + await r.text());
    return r.headers.getSetCookie().map((c) => c.split(';')[0]).filter((c) => c.startsWith('AUDIONEKT_SESSION=')).join('; ');
  };
  const gql = (cookie, query, variables) => fetch(base + '/graphql', { method: 'POST', headers: { 'content-type': 'application/json', cookie }, body: JSON.stringify({ query, variables }) }).then((r) => r.json());
  const run = Date.now().toString(36);
  const sender = await login('smoke_a_' + run);
  if (sender === null) { console.log('skipped (AUTH_DEV_LOGIN is off)'); return; }
  const recipient = await login('smoke_b_' + run);
  const me = await gql(recipient, '{ viewer { id } }');
  const ws = new WebSocket('ws://realtime:8095/ws', { headers: { cookie: recipient, origin: process.env.WS_ORIGIN } });
  const next = (pred) => new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('no matching message within 10s')), 10000);
    ws.addEventListener('message', (e) => { const m = JSON.parse(e.data); if (pred(m)) { clearTimeout(timer); resolve(m); } });
    ws.addEventListener('error', () => reject(new Error('websocket error')));
  });
  await next((m) => m.type === 'hello');
  const sent = Date.now();
  const pushed = next((m) => m.type === 'notification');
  const res = await gql(sender, 'mutation (\$id: ID!) { sendFriendRequest(userId: \$id) { __typename } }', { id: me.data.viewer.id });
  if (res.errors) throw new Error(JSON.stringify(res.errors));
  const m = await pushed;
  ws.close();
  if (m.data?.kind !== 'friend_requested' || m.data?.summary?.actor_handle !== 'smoke_a_' + run || !m.id) throw new Error(JSON.stringify(m));
  console.log('friend request pushed to the recipient socket in ' + (Date.now() - sent) + ' ms');
})().catch((e) => { console.error(e.message); process.exit(1); })") || fail "realtime notification delivery"
echo "ok: realtime: $delivery"

sql() { docker compose exec -T postgres sh -c 'psql -h 127.0.0.1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -tA -v ON_ERROR_STOP=1' <<<"$1"; }

migrations=$(sql "SELECT version || ':' || success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank;")
grep -qx '1:true' <<<"$migrations" || fail "flyway_schema_history has no successful V1: $migrations"
extensions=$(sql "SELECT string_agg(extname, ',' ORDER BY extname) FROM pg_extension WHERE extname IN ('pgcrypto', 'postgis');")
[[ "$extensions" == "pgcrypto,postgis" ]] || fail "extensions: $extensions"
echo "ok: Flyway V1 applied; extensions $extensions"

# Seed data (INGEST_MODE=fixtures, the default): ingestion is healthy only after the seed.
venues=$(sql "SELECT count(DISTINCT venue_id) FROM shows WHERE starts_at >= now();")
(( venues >= 20 )) || fail "only $venues venues with upcoming shows"
places=$(sql "SELECT count(*) || ':' || count(DISTINCT category) FROM places;")
(( ${places%%:*} >= 30 )) && [[ "${places##*:}" == 4 ]] || fail "places (count:categories) $places"
both=$(sql "SELECT count(*) FROM (SELECT place_id FROM place_sources GROUP BY place_id HAVING count(DISTINCT source) = 2) x;")
(( both >= 1 )) || fail "no place has both OSM and Overture sources"
neighborhoods=$(sql "SELECT count(*) FROM neighborhoods WHERE ST_IsValid(boundary);")
[[ "$neighborhoods" == 77 ]] || fail "$neighborhoods valid neighborhoods, want 77"
echo "ok: seed has $venues venues with upcoming shows, ${places%%:*} places ($both in both sources), $neighborhoods neighborhoods"

# Martin: only the published tiles functions (plus basemap after `task basemap`), and a
# non-empty z12 tile over the Loop from each data source.
martin="http://$(docker compose port martin 3000)"
catalog=$(curl -fsS "$martin/catalog") || fail "martin catalog"
sources=$(python3 -c 'import json, sys; print(" ".join(sorted(json.load(sys.stdin)["tiles"])))' <<<"$catalog")
[[ "$sources" == "neighborhoods places venues" || "$sources" == "basemap neighborhoods places venues" ]] \
  || fail "martin sources: $sources"
for src in venues places neighborhoods; do
  read -r code bytes < <(curl -sS -o /dev/null -w '%{http_code} %{size_download}\n' "$martin/$src/12/1050/1521")
  [[ "$code" == 200 ]] && (( bytes > 0 )) || fail "martin $src z12 Chicago tile: HTTP $code, $bytes bytes"
done
echo "ok: martin serves $sources; z12 Chicago tiles are non-empty"
