#!/usr/bin/env bash
# Builds the core API, BFF, realtime and ingestion images, pushes them to the k3d registry and
# installs every chart (`task k8s:deploy`). Run `task k8s:secrets` first.
set -euo pipefail
# So a failed image build inside $(build ...) stops the deploy.
shopt -s inherit_errexit
cd "$(dirname "$0")/../.."
namespace=${K8S_NAMESPACE:-audionekt}
registry=${K8S_REGISTRY:-localhost:5111}
# The same registry, as the cluster's nodes see it.
cluster_registry=${K8S_CLUSTER_REGISTRY:-audionekt-registry:5111}

set -a
# shellcheck disable=SC1091
. ./.env
set +a

# build <name> <context> [dockerfile]: builds, pushes and prints a tag that changes with the image.
build() {
  local name=$1 context=$2 dockerfile=${3:-$2/Dockerfile}
  docker build -q -t "audionekt/$name:dev" -f "$dockerfile" "$context" >/dev/null
  local tag
  tag=sha-$(docker image inspect -f '{{.Id}}' "audionekt/$name:dev" | cut -d: -f2 | cut -c1-12)
  docker tag "audionekt/$name:dev" "$registry/$name:$tag"
  docker push -q "$registry/$name:$tag" >/dev/null
  echo "$tag"
}

# install <chart> [helm args...]
install() {
  local chart=$1
  shift
  helm dependency build "deploy/helm/$chart" >/dev/null
  helm upgrade --install "$chart" "deploy/helm/$chart" --namespace "$namespace" --create-namespace \
    --wait --timeout 10m "$@"
}

echo "building images"
core_tag=$(build core-api services/core-api)
bff_tag=$(build bff . apps/bff/Dockerfile)
realtime_tag=$(build realtime services/realtime)
ingestion_tag=$(build ingestion services/ingestion)

# Traefik's long idle timeout for /ws; k3s rolls Traefik out again only when it changes.
kubectl apply -f deploy/k3d/traefik.yaml

install network-policies
install core-api \
  --set image.repository="$cluster_registry/core-api" --set image.tag="$core_tag" \
  --set-string env.AUTH_DEV_LOGIN="${AUTH_DEV_LOGIN:-false}" \
  --set-string env.ADMIN_IDENTITIES="${ADMIN_IDENTITIES:-}" \
  --set-string env.DB_NAME="${POSTGRES_DB:?set in .env}"
install bff --set image.repository="$cluster_registry/bff" --set image.tag="$bff_tag"
install martin --set-string env.POSTGRES_DB="$POSTGRES_DB"
# .env's web app origins plus the ingress host (commas escaped for --set-string).
origins="${REALTIME_ALLOWED_ORIGINS:-http://localhost:3000},http://audionekt.localhost"
install realtime --set image.repository="$cluster_registry/realtime" --set image.tag="$realtime_tag" \
  --set-string env.REALTIME_ALLOWED_ORIGINS="${origins//,/\\,}"
# After core-api, whose migrations create ingestion's tables. Helm waits for the seed Job.
install ingestion --set image.repository="$cluster_registry/ingestion" --set image.tag="$ingestion_tag" \
  --set-string env.DB_NAME="$POSTGRES_DB" --set-string env.INGEST_MODE="${INGEST_MODE:-fixtures}"
kubectl -n "$namespace" get cronjobs
kubectl -n "$namespace" get pods
