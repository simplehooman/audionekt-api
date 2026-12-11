# ADR-0009: Infrastructure and deployment

**Status:** accepted · 2026-12-06

## Decision

Everything runs locally, first under Docker Compose and then on a local Kubernetes cluster with the full tooling, until the very end of the roadmap. Public hosting is on AWS and is the last step. Free-tier tooling only.

| Stage | Setup |
| --- | --- |
| Local (now) | Docker Compose: Postgres + PostGIS, RabbitMQ, Redis, core API, BFF, ingestion, realtime, Martin |
| CI | GitHub Actions: build, test, lint, image build per changed service on every PR |
| Local Kubernetes (Phase 4) | k3d, Helm, Tilt, Traefik ingress (see below) |
| First deploy (final phase) | Services via k3s on AWS EC2; frontend on Vercel; DNS and edge on Cloudflare |
| Later | Managed Postgres (RDS) if cost allows |
| Optional, last (Phase 10) | Istio service mesh in ambient mode |

## Kubernetes path

1. Build and iterate on Docker Compose until the stack is stable.
2. Convert each service to Kubernetes manifests (Helm or Kustomize) and run them on a local cluster with kind or k3d. Tilt (or Skaffold) rebuilds and redeploys on save so the inner loop stays fast. Covers deployments, services, ingress, config maps, secrets and health probes.
3. Deploy with k3s on a single EC2 instance at first public launch. Managed EKS is ruled out: its control-plane fee breaks the free-tier rule.
4. Postgres, RabbitMQ and Redis stay outside the cluster at first; stateful workloads are the hardest part of Kubernetes and are not worth fighting early.
5. Service mesh comes last and stays optional (Phase 10): Istio in ambient mode, which runs one shared proxy per node instead of a sidecar per pod, tried on the local cluster before production. With a handful of services on one node, a mesh adds learning value more than operational value, so it never blocks a release. Its main job here is identity-based access: core-api accepts traffic only from the BFF and realtime service accounts, except `GET /actuator/health/*`. Path rules need a waypoint proxy in front of core-api. Phase 4 already gets a coarser version of this with a Kubernetes NetworkPolicy (only pods labeled bff or realtime may reach core-api); Istio replaces label-based trust with mTLS identities.

## Local Kubernetes (recorded 2026-12-11, Phase 4)

- **Cluster: k3d.** It runs k3s, the same distribution as the first deploy (Phase 9), and k3s ships a NetworkPolicy controller. kind is dropped.
- **Manifests: Helm charts** under `deploy/helm/`, one per service plus shared helpers. Kustomize is dropped.
- **Inner loop: Tilt.** Skaffold is dropped.
- **Ingress: Traefik,** bundled with k3s. The core API gets no ingress.
- **Stateful services stay outside the cluster:** Postgres, RabbitMQ and Redis keep running in Compose; pods reach them through the host.
- **Ingestion runs as CronJobs,** one per source.
- **Docker Compose stays the default** (`task up`). Kubernetes is the additional `task k8s:up` path.
- **NetworkPolicy:** core-api accepts traffic only from the bff and realtime pods, plus kubelet health probes. This is the coarse, label-based version of Phase 10's Istio rule.

## Repo tooling

Native tools behind a root Taskfile: Gradle for Kotlin, a Go workspace for the Go services, pnpm workspaces for TypeScript. CI uses path filters so only changed services build.

## Consequences

Compose is the contract every agent and human runs against, so `task up` must bring the whole stack to a working state with seed data. Development machine is Apple Silicon: every image must have a native arm64 build.
