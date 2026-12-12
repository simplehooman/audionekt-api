#!/usr/bin/env bash
# Builds each chart's Secret from .env (`task k8s:secrets`). Values never reach the repo,
# the charts or the terminal.
set -euo pipefail
cd "$(dirname "$0")/../.."
namespace=${K8S_NAMESPACE:-audionekt}

set -a
# shellcheck disable=SC1091
. ./.env
set +a

need() {
  for name in "$@"; do
    if [ -z "${!name:-}" ]; then
      echo "secrets: $name is empty in .env" >&2
      exit 1
    fi
  done
}
need POSTGRES_USER POSTGRES_PASSWORD TILES_DB_PASSWORD REDIS_PASSWORD RABBITMQ_DEFAULT_USER RABBITMQ_DEFAULT_PASS

kubectl get namespace "$namespace" >/dev/null 2>&1 || kubectl create namespace "$namespace" >/dev/null

# secret <name> <KEY=ENV_VAR>... (KEY in the Secret, ENV_VAR from .env)
secret() {
  local name=$1
  shift
  local args=()
  local pair var
  for pair in "$@"; do
    var=${pair#*=}
    args+=("--from-literal=${pair%%=*}=${!var:-}")
  done
  kubectl -n "$namespace" create secret generic "$name" "${args[@]}" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
  echo "secret/$name applied"
}

secret core-api-secrets \
  DB_USER=POSTGRES_USER DB_PASSWORD=POSTGRES_PASSWORD TILES_DB_PASSWORD=TILES_DB_PASSWORD \
  RABBITMQ_USERNAME=RABBITMQ_DEFAULT_USER RABBITMQ_PASSWORD=RABBITMQ_DEFAULT_PASS \
  DISCORD_CLIENT_ID=DISCORD_CLIENT_ID DISCORD_CLIENT_SECRET=DISCORD_CLIENT_SECRET \
  TWITCH_CLIENT_ID=TWITCH_CLIENT_ID TWITCH_CLIENT_SECRET=TWITCH_CLIENT_SECRET \
  LAUNCHDARKLY_SDK_KEY=LAUNCHDARKLY_SDK_KEY
secret bff-secrets REDIS_PASSWORD=REDIS_PASSWORD
secret realtime-secrets \
  REDIS_PASSWORD=REDIS_PASSWORD RABBITMQ_USERNAME=RABBITMQ_DEFAULT_USER RABBITMQ_PASSWORD=RABBITMQ_DEFAULT_PASS
secret ingestion-secrets \
  DB_USER=POSTGRES_USER DB_PASSWORD=POSTGRES_PASSWORD \
  RABBITMQ_USERNAME=RABBITMQ_DEFAULT_USER RABBITMQ_PASSWORD=RABBITMQ_DEFAULT_PASS \
  TICKETMASTER_API_KEY=TICKETMASTER_API_KEY
secret martin-secrets TILES_DB_PASSWORD=TILES_DB_PASSWORD
