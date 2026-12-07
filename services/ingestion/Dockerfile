# syntax=docker/dockerfile:1
# Multi-stage build. Both base images are multi-arch, so this builds a native
# arm64 image on Apple Silicon and amd64 in CI. cgo is on for DuckDB (the overture
# source), so the runtime image is distroless/cc, which carries glibc and libstdc++.
FROM golang:1.27-trixie AS build
WORKDIR /src
ENV GOWORK=off CGO_ENABLED=1
COPY go.mod go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY . .
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go build -trimpath -ldflags="-s -w" -o /out/ingestion ./cmd/ingestion

FROM gcr.io/distroless/cc-debian13:nonroot
COPY --from=build /out/ingestion /ingestion
# Committed fixtures for INGEST_MODE=fixtures (the default).
COPY fixtures /fixtures
USER nonroot:nonroot
EXPOSE 8090
# /healthz is 503 while an empty database is seeded; live seeds can take minutes.
HEALTHCHECK --interval=10s --timeout=5s --start-period=15m --start-interval=2s --retries=6 CMD ["/ingestion", "healthcheck"]
ENTRYPOINT ["/ingestion"]
CMD ["serve"]
