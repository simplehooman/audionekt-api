#!/usr/bin/env bash
# Smoke test for the local data stack. Run after `task up`.
set -euo pipefail
cd "$(dirname "$0")/../.."

fail() { echo "FAIL: $*" >&2; exit 1; }

for svc in postgres rabbitmq redis core-api; do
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
