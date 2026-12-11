# syntax=docker/dockerfile:1
# Multi-stage build. Both base images are multi-arch, so this builds a native arm64
# image on Apple Silicon and amd64 in CI. The binary is static (no cgo), so the runtime
# image is distroless/static.
FROM golang:1.27-trixie AS build
WORKDIR /src
ENV GOWORK=off CGO_ENABLED=0
COPY go.mod go.sum ./
RUN --mount=type=cache,target=/go/pkg/mod go mod download
COPY . .
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go build -trimpath -ldflags="-s -w" -o /out/realtime ./cmd/realtime

FROM gcr.io/distroless/static-debian13:nonroot
COPY --from=build /out/realtime /realtime
USER nonroot:nonroot
EXPOSE 8095
HEALTHCHECK --interval=10s --timeout=5s --start-period=10s --retries=6 CMD ["/realtime", "healthcheck"]
ENTRYPOINT ["/realtime"]
CMD ["serve"]
