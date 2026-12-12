# Local Kubernetes

The extra local path from ADR-0009: core-api, the BFF, Martin, realtime and ingestion on a k3d cluster, installed with Helm, behind the Traefik ingress that k3s bundles. Docker Compose (`task up`) stays the default; this is for trying out the Kubernetes setup.

Postgres, RabbitMQ and Redis keep running in Compose. Pods reach them through `host.k3d.internal`.

## Prerequisites

Docker (or OrbStack), Task, plus:

| Tool | Install (macOS) | Used for |
| --- | --- | --- |
| [k3d](https://k3d.io) 5.x | `brew install k3d` | the cluster and its registry |
| [Helm](https://helm.sh) 3.x | `brew install helm` | the charts |
| [kubectl](https://kubernetes.io/docs/tasks/tools/) | `brew install kubectl` | everything else |
| [yq](https://github.com/mikefarah/yq) 4.x | `brew install yq` | `task k8s:lint` only |

Port 80 must be free for the ingress, and 5111 for the registry.

## Commands

```sh
task infra:up     # Postgres, RabbitMQ and Redis in Compose (not the app services)
task k8s:up       # k3d cluster "audionekt" + registry; switches kubectl to k3d-audionekt
task k8s:secrets  # Secrets from .env (rerun after changing it)
task k8s:deploy   # build and push the images, install the charts, wait for them
task k8s:test     # ingress smoke checks, including WebSocket delivery across both realtime replicas
task k8s:lint     # helm lint and render checks, no cluster needed
task k8s:down     # delete the cluster; Compose keeps running
```

Then:
- http://audionekt.localhost/graphql serves the BFF, with Apollo Sandbox.
- `/auth/*` is the BFF's sign-in proxy.
- `/tiles/*` is Martin, for example http://audionekt.localhost/tiles/catalog.
- `/ws` is realtime's WebSocket, which `clientConfig.realtimeUrl` points to (`ws://audionekt.localhost/ws`).

The core API has no ingress: only pods in the cluster reach it, at `http://core-api:8080`. Its database migrations run when it starts, as in Compose.

Running both stacks at once is fine: they share Postgres, and realtime pods and Compose's realtime share the work queue.

### Ingestion

Ingestion has no long-running pod. It runs as Jobs:
- **One CronJob per source:** `ingestion-ticketmaster`, `-osm`, `-overture` and `-neighborhoods`. Each runs `sync <source>`, which publishes its outbox events to RabbitMQ and deletes old ones before it exits. The schedules are P1-8's intervals as cron, in `values.yaml` (`cronJobs.<source>.schedule`). Runs never overlap (`concurrencyPolicy: Forbid`); a failed run is retried twice, and the last 3 successful and 3 failed Jobs are kept.
- **The seed Job:** a post-install and post-upgrade hook running `seed`. On an empty database (no venues) it runs every source once, in order; otherwise it does nothing. `task k8s:deploy` waits for it.

`INGEST_MODE` comes from `.env` (`fixtures` by default, no network). In fixtures mode, each daily ticketmaster run moves the fixture show dates forward a day, so saved fixture shows produce `show_rescheduled` notifications, as `task ingest -- ticketmaster` does in Compose. To stop a source's runs, set `cronJobs.<source>.suspend=true`.

Run a source now:

```sh
kubectl -n audionekt create job --from=cronjob/ingestion-osm test-osm
kubectl -n audionekt logs -f job/test-osm
kubectl -n audionekt delete job test-osm
```

### Realtime

Two replicas behind the `realtime` Service. They share the `realtime.notifications` queue and fan out through Redis, so a notification reaches a socket on either replica. Traefik proxies the WebSocket upgrade on `/ws`. `task k8s:deploy` gives Traefik's web entrypoint a 1 h idle timeout (`k3d/traefik.yaml`), and realtime pings every 25 s, so a socket stays open until the client or replica closes it.

## Layout

| Path | What |
| --- | --- |
| `k3d/traefik.yaml` | Traefik settings (`HelmChartConfig`): the web entrypoint's 1 h idle timeout |
| `k3d/cluster.yaml` | Cluster config: one server, port 80 → Traefik, registry `audionekt-registry` (host `localhost:5111`), network `k3d-audionekt` |
| `helm/audionekt-lib` | Library chart: labels, ServiceAccount, ConfigMap, Service, Deployment, Ingress, and the pod spec for Jobs |
| `helm/core-api`, `helm/bff`, `helm/martin`, `helm/realtime`, `helm/ingestion` | One chart per service; their `values.yaml` are the local settings |
| `scripts/` | What the `k8s:*` and `infra:up` tasks run |
| `compose.k3d-linux.yml` | Linux only: also publishes the stateful services on the k3d network's gateway |
| `tests/` | `charts.sh` (`task k8s:lint`) and `k8s-smoke.sh` (`task k8s:test`) |

Every chart gets:
- **Its own ServiceAccount**, with no API token mounted. Istio identities attach to these in Phase 10.
- **Probes:** liveness and readiness for every Deployment. The core API also has a startup probe, so migrations can take their time. Ingestion's Jobs have none.
- **Resources:** requests and limits.
- **Security context:** non-root, read-only root filesystem (with a writable `/tmp` emptyDir), no privilege escalation, all capabilities dropped, RuntimeDefault seccomp.
- **Config** from its ConfigMap (`env` in values) and **secrets** from `<chart>-secrets`.
- **An `app=<chart>` label**, which NetworkPolicies (P4-13) select on.

## Secrets

`task k8s:secrets` reads `.env` and applies five Secrets:

| Secret | Keys |
| --- | --- |
| `core-api-secrets` | `DB_USER`, `DB_PASSWORD`, `TILES_DB_PASSWORD`, `DISCORD_CLIENT_ID`/`_SECRET`, `TWITCH_CLIENT_ID`/`_SECRET`, `LAUNCHDARKLY_SDK_KEY` |
| `bff-secrets` | `REDIS_PASSWORD` |
| `martin-secrets` | `TILES_DB_PASSWORD` |
| `realtime-secrets` | `REDIS_PASSWORD`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` |
| `ingestion-secrets` | `DB_USER`, `DB_PASSWORD`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`, `TICKETMASTER_API_KEY` |

The charts never create Secrets or carry a default password; a pod without its Secret doesn't start. `task k8s:lint` fails if a chart renders a Secret or puts a credential in a ConfigMap or `values.yaml`.

`task k8s:deploy` also takes `AUTH_DEV_LOGIN`, `ADMIN_IDENTITIES`, `POSTGRES_DB`, `REALTIME_ALLOWED_ORIGINS` and `INGEST_MODE` from `.env`, so it works the same as in Compose.

## How pods reach Compose

`host.k3d.internal` resolves differently depending on the platform:
- **Docker Desktop and OrbStack (macOS):** it reaches the Mac's loopback, where Compose already publishes Postgres (5432), RabbitMQ (5672) and Redis (6379) on `127.0.0.1`.
- **Linux:** it is the gateway of the `k3d-audionekt` Docker network. `task infra:up` creates that network first, then publishes the three services on its gateway too, through `compose.k3d-linux.yml`. Nothing is published on other interfaces.

## Debugging a pod

```sh
kubectl config use-context k3d-audionekt
kubectl -n audionekt get pods,svc,ingress
kubectl -n audionekt describe pod -l app=core-api        # events: image pulls, probe failures, OOM kills
kubectl -n audionekt logs deploy/core-api -f             # add --previous after a crash
kubectl -n audionekt port-forward svc/core-api 8080:8080 # the core API from the host, e.g. /actuator/health
kubectl -n audionekt run debug --rm -it --image=busybox:1.37 -- sh   # nc -zv host.k3d.internal 5432
helm -n audionekt get values core-api                    # what was installed
kubectl -n audionekt get cronjobs,jobs                   # ingestion runs; logs: kubectl -n audionekt logs job/<name>
```

Common problems:
- **`CreateContainerConfigError`:** the Secret is missing. Run `task k8s:secrets`.
- **Core API not ready:** usually Postgres is unreachable. Is `task infra:up` running, and on Linux did it run after the network existed?
- **`task k8s:deploy` times out on ingestion:** the seed Job failed. `kubectl -n audionekt logs job/ingestion-seed` says which source.
- **`ErrImagePull`:** the image wasn't pushed to `localhost:5111`. Rerun `task k8s:deploy`.
- **`audionekt.localhost` doesn't resolve:** browsers and recent curl resolve `*.localhost` to loopback. With older tools, use `curl --resolve audionekt.localhost:80:127.0.0.1 ...`.
