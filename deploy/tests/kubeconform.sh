#!/usr/bin/env bash
# Validates every chart's rendered manifests, and the k3d manifests, against the Kubernetes
# version that deploy/k3d/cluster.yaml pins (`task k8s:lint`, CI `deploy / lint`).
# Needs helm, yq (mikefarah) and kubeconform.
set -euo pipefail
cd "$(dirname "$0")/.."

image=$(yq '.image' k3d/cluster.yaml)
version=${image#*:v}
version=${version%%-k3s*}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "FAIL: no Kubernetes version in k3d/cluster.yaml image ($image)" >&2; exit 1; }

{
  for chart in helm/*/; do
    chart=$(basename "$chart")
    [ "$chart" = audionekt-lib ] && continue
    helm dependency build "helm/$chart" >/dev/null
    helm template "$chart" "helm/$chart" --namespace audionekt --set image.tag=test
    echo ---
  done
  cat k3d/traefik.yaml
} | kubeconform -strict -summary -kubernetes-version "$version" \
  `# k3s's own CRD (HelmChartConfig) has no schema in the Kubernetes catalog.` \
  -skip HelmChartConfig -
