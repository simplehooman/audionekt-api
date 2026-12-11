#!/usr/bin/env bash
# Starts Postgres, RabbitMQ and Redis in Compose for the k3d cluster (`task infra:up`).
set -euo pipefail
cd "$(dirname "$0")/../.."

network=k3d-audionekt
docker network inspect "$network" >/dev/null 2>&1 || docker network create "$network" >/dev/null

files=(-f docker-compose.yml)
if [ "$(uname -s)" = Linux ]; then
  K3D_HOST_IP=$(docker network inspect "$network" --format '{{(index .IPAM.Config 0).Gateway}}')
  export K3D_HOST_IP
  files+=(-f deploy/compose.k3d-linux.yml)
fi
docker compose "${files[@]}" up -d --wait postgres rabbitmq redis
