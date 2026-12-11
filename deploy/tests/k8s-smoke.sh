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

exit $fail
