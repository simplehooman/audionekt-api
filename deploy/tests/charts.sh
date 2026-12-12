#!/usr/bin/env bash
# Lints and renders every chart, then checks the rules from P4-11 and P4-12 (`task k8s:lint`):
# one ServiceAccount each, probes, requests and limits, non-root and read-only root
# filesystem, no Secret or default password in a chart, no Ingress for the core API, two
# realtime replicas behind /ws, ingestion's CronJobs and seed hook Job, and the P4-13
# NetworkPolicies.
# Needs helm and yq (mikefarah).
set -euo pipefail
cd "$(dirname "$0")/../helm"
fail=0
bad() { echo "FAIL: $*" >&2; fail=1; }

# pod <chart> <rendered> <yq path to a pod template>: the security and config rules every pod
# follows, Deployment or Job.
pod() {
  local chart=$1 out=$2 path=$3 what=$4
  q() { printf '%s\n' "$out" | yq ea "$1" -; }
  [ "$(q "$path.spec.serviceAccountName")" = "$chart" ] || bad "$what: pods don't use its ServiceAccount"
  [ "$(q "$path.spec.automountServiceAccountToken")" = false ] || bad "$what: mounts an API token"
  [ "$(q "$path.metadata.labels.app")" = "$chart" ] || bad "$what: pods need app=$chart"
  [ "$(q "$path.spec.securityContext.runAsNonRoot")" = true ] || bad "$what: not runAsNonRoot"
  local c="$path.spec.containers[0]"
  [ "$(q "$c.securityContext.readOnlyRootFilesystem")" = true ] || bad "$what: root filesystem is writable"
  [ "$(q "$c.securityContext.allowPrivilegeEscalation")" = false ] || bad "$what: allows privilege escalation"
  [ "$(q "$c.securityContext.capabilities.drop[0]")" = ALL ] || bad "$what: keeps capabilities"
  for field in resources.requests.cpu resources.requests.memory resources.limits.cpu resources.limits.memory; do
    [ "$(q "$c.$field")" != null ] || bad "$what: no $field"
  done
  [ "$(q "$c.envFrom[0].configMapRef.name")" = "$chart" ] || bad "$what: config doesn't come from its ConfigMap"
  [ "$(q "$c.envFrom[1].secretRef.name")" = "$chart-secrets" ] || bad "$what: secrets don't come from $chart-secrets"
}

for chart in core-api bff martin realtime ingestion; do
  before=$fail
  fail=0
  helm dependency build "$chart" >/dev/null
  # A tag, as `task k8s:deploy` sets one.
  helm lint --strict "$chart" --set image.tag=test >/dev/null || bad "$chart: helm lint"
  out=$(helm template "$chart" "$chart" --namespace audionekt --set image.tag=test)

  # Names of the rendered objects of a kind, one per line.
  kinds() { printf '%s\n' "$out" | yq ea "[select(.kind == \"$1\") | .metadata.name] | .[]" -; }

  [ "$(kinds ServiceAccount)" = "$chart" ] || bad "$chart: needs exactly its own ServiceAccount"
  [ "$(kinds Secret)" = "" ] || bad "$chart: renders a Secret; secrets come from task k8s:secrets"
  if [ "$chart" = ingestion ]; then
    # No long-running Deployment: CronJobs per source, and the seed Job.
    [ "$(kinds Deployment)" = "" ] || bad "ingestion: renders a Deployment"
    [ "$(kinds CronJob | sort | tr '\n' ' ')" = "ingestion-neighborhoods ingestion-osm ingestion-overture ingestion-ticketmaster " ] \
      || bad "ingestion: CronJobs are $(kinds CronJob | tr '\n' ' ')"
    for source in neighborhoods osm overture ticketmaster; do
      cj() { printf '%s\n' "$out" | yq ea "select(.kind == \"CronJob\" and .metadata.name == \"ingestion-$source\") | $1" -; }
      [ "$(cj '.spec.jobTemplate.spec.template.spec.containers[0].args | join(" ")')" = "sync $source" ] || bad "ingestion-$source: doesn't run sync $source"
      [ "$(cj '.spec.concurrencyPolicy')" = Forbid ] || bad "ingestion-$source: concurrencyPolicy isn't Forbid"
      for field in schedule successfulJobsHistoryLimit failedJobsHistoryLimit jobTemplate.spec.backoffLimit; do
        [ "$(cj ".spec.$field")" != null ] || bad "ingestion-$source: no $field"
      done
      pod ingestion "$out" "select(.kind == \"CronJob\" and .metadata.name == \"ingestion-$source\") | .spec.jobTemplate.spec.template" "ingestion-$source"
    done
    seed() { printf '%s\n' "$out" | yq ea "select(.kind == \"Job\" and .metadata.name == \"ingestion-seed\") | $1" -; }
    [ "$(seed '.metadata.annotations["helm.sh/hook"]')" = "post-install,post-upgrade" ] || bad "ingestion-seed: not a post-install,post-upgrade hook"
    [ "$(seed '.spec.template.spec.containers[0].args | join(" ")')" = seed ] || bad "ingestion-seed: doesn't run seed"
    pod ingestion "$out" 'select(.kind == "Job") | .spec.template' ingestion-seed
  else
    [ "$(kinds Deployment)" = "$chart" ] || bad "$chart: needs exactly one Deployment"
    pod "$chart" "$out" 'select(.kind == "Deployment") | .spec.template' "$chart"
    dep() { printf '%s\n' "$out" | yq ea "select(.kind == \"Deployment\") | $1" -; }
    for field in livenessProbe readinessProbe; do
      [ "$(dep ".spec.template.spec.containers[0].$field")" != null ] || bad "$chart: no $field"
    done
  fi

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
    realtime) [ "$paths" = "/ws " ] || bad "realtime Ingress paths: $paths" ;;
    ingestion) [ "$paths" = "" ] || bad "ingestion must have no Ingress (has $paths)" ;;
  esac
  [ $fail = 0 ] && echo "ok: $chart"
  [ $before = 0 ] || fail=1
done

# Two realtime replicas, so delivery across instances is exercised.
replicas=$(helm template realtime realtime --set image.tag=test | yq ea 'select(.kind == "Deployment") | .spec.replicas' -)
[ "$replicas" = 2 ] || bad "realtime: $replicas replicas, want 2"
# clientConfig.realtimeUrl is the realtime ingress route.
url=$(helm template bff bff --set image.tag=test | yq ea 'select(.kind == "ConfigMap") | .data.REALTIME_PUBLIC_URL' -)
[ "$url" = ws://audionekt.localhost/ws ] || bad "bff REALTIME_PUBLIC_URL is $url"

# Traefik's long idle timeout for WebSockets.
idle=$(yq '.spec.valuesContent' ../k3d/traefik.yaml | yq '.ports.web.transport.respondingTimeouts.idleTimeout')
[ "$idle" = 3600s ] || bad "traefik web idleTimeout is $idle"

# NetworkPolicies: default-deny ingress, the ingress controller to the edge apps, and only the
# BFF and realtime to core-api.
helm lint --strict network-policies >/dev/null || bad "network-policies: helm lint"
np=$(helm template network-policies network-policies --namespace audionekt)
npq() { printf '%s\n' "$np" | yq ea "$1" -; }
[ "$(npq '[.metadata.name] | .[]' | sort | tr '\n' ' ')" = "bff-from-ingress core-api-from-clients default-deny-ingress martin-from-ingress realtime-from-ingress " ] \
  || bad "network-policies: unexpected policies"
[ "$(npq 'select(.metadata.name == "default-deny-ingress") | (.spec.podSelector | length) + (.spec.ingress | length)')" = 0 ] \
  || bad "default-deny-ingress must select every pod and allow nothing"
[ "$(npq 'select(.metadata.name == "core-api-from-clients") | .spec.ingress[0].from[0].podSelector.matchExpressions[0].values | sort | join(",")')" = bff,realtime ] \
  || bad "core-api must accept only bff and realtime"
[ "$(npq 'select(.metadata.name == "core-api-from-clients") | .spec.ingress | length')" = 1 ] || bad "core-api has extra allow rules"
for app in bff realtime martin; do
  [ "$(npq "select(.metadata.name == \"$app-from-ingress\") | .spec.ingress[0].from[0].podSelector.matchLabels[\"app.kubernetes.io/name\"]")" = traefik ] \
    || bad "$app-from-ingress must admit only Traefik"
done
[ "$(npq 'select(.spec.podSelector.matchLabels.app == "ingestion")' | wc -c)" -le 1 ] || bad "ingestion must need nothing inbound"
[ $fail = 0 ] && echo "ok: network-policies"

# A missing image tag is an error, not a silently broken Deployment.
if helm template core-api core-api >/dev/null 2>&1; then bad "core-api renders without image.tag"; fi

exit $fail
