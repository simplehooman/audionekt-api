#!/usr/bin/env bash
# Lints and renders every chart, then checks the rules from P4-11 (`task k8s:lint`):
# one ServiceAccount each, probes, requests and limits, non-root and read-only root
# filesystem, no Secret or default password in a chart, and no Ingress for the core API.
# Needs helm and yq (mikefarah).
set -euo pipefail
cd "$(dirname "$0")/../helm"
fail=0
bad() { echo "FAIL: $*" >&2; fail=1; }

for chart in core-api bff martin; do
  before=$fail
  fail=0
  helm dependency build "$chart" >/dev/null
  # A tag, as `task k8s:deploy` sets one.
  helm lint --strict "$chart" --set image.tag=test >/dev/null || bad "$chart: helm lint"
  out=$(helm template "$chart" "$chart" --namespace audionekt --set image.tag=test)

  kinds() { printf '%s\n' "$out" | yq ea "select(.kind == \"$1\") | .metadata.name" -; }

  [ "$(kinds ServiceAccount)" = "$chart" ] || bad "$chart: needs exactly its own ServiceAccount"
  [ "$(kinds Secret)" = "" ] || bad "$chart: renders a Secret; secrets come from task k8s:secrets"
  [ "$(kinds Deployment)" = "$chart" ] || bad "$chart: needs exactly one Deployment"

  dep() { printf '%s\n' "$out" | yq ea "select(.kind == \"Deployment\") | $1" -; }
  [ "$(dep '.spec.template.spec.serviceAccountName')" = "$chart" ] || bad "$chart: pods don't use its ServiceAccount"
  [ "$(dep '.spec.template.spec.automountServiceAccountToken')" = false ] || bad "$chart: mounts an API token"
  [ "$(dep '.spec.template.metadata.labels.app')" = "$chart" ] || bad "$chart: pods need app=$chart"
  [ "$(dep '.spec.template.spec.securityContext.runAsNonRoot')" = true ] || bad "$chart: not runAsNonRoot"
  c='.spec.template.spec.containers[0]'
  [ "$(dep "$c.securityContext.readOnlyRootFilesystem")" = true ] || bad "$chart: root filesystem is writable"
  [ "$(dep "$c.securityContext.allowPrivilegeEscalation")" = false ] || bad "$chart: allows privilege escalation"
  [ "$(dep "$c.securityContext.capabilities.drop[0]")" = ALL ] || bad "$chart: keeps capabilities"
  for field in livenessProbe readinessProbe resources.requests.cpu resources.requests.memory resources.limits.cpu resources.limits.memory; do
    [ "$(dep "$c.$field")" != null ] || bad "$chart: no $field"
  done
  [ "$(dep "$c.envFrom[0].configMapRef.name")" = "$chart" ] || bad "$chart: config doesn't come from its ConfigMap"
  [ "$(dep "$c.envFrom[1].secretRef.name")" = "$chart-secrets" ] || bad "$chart: secrets don't come from $chart-secrets"

  # Nothing that looks like a credential in a ConfigMap or the chart's values.
  if printf '%s\n' "$out" | yq ea 'select(.kind == "ConfigMap") | .data | keys | .[]' - | grep -Eiq 'password|secret|token|sdk_key'; then
    bad "$chart: a ConfigMap carries a credential"
  fi
  if grep -Ei '(password|secret|sdk_key)[a-z_]*: *[^ #]' "$chart/values.yaml" | grep -Evq '^ *secret: (true|false) *$'; then
    bad "$chart: values.yaml sets a credential"
  fi

  paths=$(printf '%s\n' "$out" | yq ea 'select(.kind == "Ingress") | .spec.rules[].http.paths[].path' - | sort | tr '\n' ' ')
  case $chart in
    core-api) [ "$paths" = "" ] || bad "core-api must have no Ingress (has $paths)" ;;
    bff) [ "$paths" = "/auth /graphql " ] || bad "bff Ingress paths: $paths" ;;
    martin) [ "$paths" = "/tiles " ] || bad "martin Ingress paths: $paths" ;;
  esac
  [ $fail = 0 ] && echo "ok: $chart"
  [ $before = 0 ] || fail=1
done

# A missing image tag is an error, not a silently broken Deployment.
if helm template core-api core-api >/dev/null 2>&1; then bad "core-api renders without image.tag"; fi

exit $fail
