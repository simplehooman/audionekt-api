#!/usr/bin/env bash
# Checks the NetworkPolicies on the running cluster (P4-13, `task k8s:policy-test`):
# - a throwaway pod labeled app=intruder reaches none of core-api, the BFF, realtime or Martin;
# - a BFF pod reaches core-api;
# - every Deployment is ready, so kubelet probes still get through.
# Run `task k8s:test` too: it checks that the ingress still reaches the BFF, realtime and Martin.
set -euo pipefail
namespace=${K8S_NAMESPACE:-audionekt}
image=${POLICY_TEST_IMAGE:-busybox:1.37}
k() { kubectl -n "$namespace" "$@"; }
fail=0
ok() { echo "ok: $*"; }
bad() { echo "FAIL: $*" >&2; fail=1; }

policies=$(k get networkpolicy -o name | sort | tr '\n' ' ')
case $policies in
  *networkpolicy.networking.k8s.io/default-deny-ingress*) ok "policies: ${policies% }" ;;
  *) bad "no default-deny-ingress policy (have: $policies)" ;;
esac

# The intruder first resolves core-api (so a pod that can't run doesn't pass as "blocked"),
# then prints one line per target: "<name> blocked" or "<name> reachable".
script='
nslookup core-api.'"$namespace"'.svc.cluster.local >/dev/null 2>&1 || { echo "dns failed"; exit 0; }
for target in core-api:8080/actuator/health/liveness bff:4000/healthz realtime:8095/healthz martin:3000/tiles/health; do
  name=${target%%:*}
  if wget -q -T 3 -O /dev/null "http://$target" 2>/dev/null; then echo "$name reachable"; else echo "$name blocked"; fi
done'
out=$(k run "intruder-$RANDOM" --labels=app=intruder --image="$image" --restart=Never --rm -i --quiet \
  --command -- sh -c "$script" 2>&1) || true
for name in core-api bff realtime martin; do
  if grep -qx "$name blocked" <<<"$out"; then
    ok "app=intruder can't reach $name"
  else
    bad "app=intruder and $name: $(tr '\n' ' ' <<<"$out")"
  fi
done

if k exec deploy/bff -- node -e "fetch('http://core-api:8080/actuator/health/liveness', { signal: AbortSignal.timeout(3000) }).then((r) => process.exit(r.ok ? 0 : 1), () => process.exit(1))"; then
  ok "the BFF reaches core-api"
else
  bad "the BFF can't reach core-api"
fi

for deploy in $(k get deploy -o name); do
  want=$(k get "$deploy" -o jsonpath='{.spec.replicas}')
  ready=$(k get "$deploy" -o jsonpath='{.status.readyReplicas}')
  if [ "${ready:-0}" = "$want" ]; then ok "${deploy#*/} ready ($ready/$want): probes get through"; else bad "${deploy#*/}: ${ready:-0}/$want ready"; fi
done

exit $fail
