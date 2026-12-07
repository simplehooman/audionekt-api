# Audionekt API

Audionekt is a social network for local musicians, built around a map of their scene: venues and shows, studios, record stores and music shops, plus DIY shows and friends. Chicago is the first metro.

This repo holds the API layer: a Kotlin/Spring Boot core API, Go services for ingestion and realtime, and a GraphQL BFF. The frontend lives in a separate repo and starts only after the API phases are done.

## Status

Scaffold only. Nothing runs yet; Phase 0 makes the stack runnable. See [docs/roadmap.md](docs/roadmap.md).

## Prerequisites (from Phase 0 on)

- Docker Desktop or OrbStack (Apple Silicon: arm64 images only)
- [Task](https://taskfile.dev)
- A current LTS JDK
- Go and Node with pnpm (from Phases 1 and 2)

## Getting started

```sh
task up      # start the local stack
task test    # run all tests
task down    # stop the stack
task reset   # stop and wipe local data
```

These are stubs until the Phase 0 tickets land.

## Docs

- [Architecture decisions](docs/adr/)
- [Roadmap](docs/roadmap.md)
- [Agent instructions](AGENTS.md)
