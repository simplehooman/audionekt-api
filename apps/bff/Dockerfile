# syntax=docker/dockerfile:1
# Multi-stage build from the repo root (the pnpm workspace and lockfile live there):
#   docker build -f apps/bff/Dockerfile .
# node:26-slim is multi-arch, so this builds a native arm64 image on Apple Silicon and amd64 in CI.
FROM node:26-slim AS base
ENV PNPM_HOME=/pnpm
ENV PATH=$PNPM_HOME:$PATH
RUN npm install --global pnpm@12.28.0
WORKDIR /app
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
COPY apps/bff/package.json apps/bff/
COPY packages/contracts/package.json packages/contracts/

FROM base AS build
RUN --mount=type=cache,id=pnpm,target=/pnpm/store pnpm install --frozen-lockfile --filter @audionekt/bff
COPY apps/bff apps/bff
RUN pnpm --filter @audionekt/bff build

FROM base AS prod-deps
RUN --mount=type=cache,id=pnpm,target=/pnpm/store pnpm install --frozen-lockfile --prod --filter @audionekt/bff

FROM node:26-slim
ENV NODE_ENV=production
WORKDIR /app
COPY --from=prod-deps /app/node_modules node_modules
COPY --from=prod-deps /app/apps/bff/node_modules apps/bff/node_modules
COPY --from=build /app/apps/bff/dist apps/bff/dist
COPY apps/bff/package.json apps/bff/
WORKDIR /app/apps/bff
USER node
EXPOSE 4000
HEALTHCHECK --interval=10s --timeout=5s --start-period=10s --retries=6 \
  CMD ["node", "-e", "fetch('http://127.0.0.1:' + (process.env.PORT || 4000) + '/healthz').then((r) => process.exit(r.ok ? 0 : 1), () => process.exit(1))"]
CMD ["node", "dist/main.js"]
