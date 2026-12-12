# syntax=docker/dockerfile:1
# The BFF for Tilt (`task k8s:dev`), from the repo root: dev dependencies and the TypeScript
# sources, run by `tsx watch`. Tilt syncs edits under apps/bff/src into the container and
# tsx restarts the server, so no image rebuild. The release image is apps/bff/Dockerfile.
FROM node:26-slim
ENV PNPM_HOME=/pnpm
ENV PATH=$PNPM_HOME:$PATH
RUN npm install --global pnpm@12.28.0
WORKDIR /app
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
COPY apps/bff/package.json apps/bff/
COPY packages/contracts/package.json packages/contracts/
RUN --mount=type=cache,id=pnpm,target=/pnpm/store pnpm install --frozen-lockfile --filter @audionekt/bff
COPY --chown=node:node apps/bff/src apps/bff/src
COPY apps/bff/tsconfig.json apps/bff/
WORKDIR /app/apps/bff
USER node
EXPOSE 4000
CMD ["node_modules/.bin/tsx", "watch", "--clear-screen=false", "src/main.ts"]
