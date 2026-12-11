# Core API modules

The core API is a modular monolith ([ADR-0001](../adr/0001-architecture.md)). Its top-level modules are `users`, `social`, `places`, `events`, `listings` and `notifications`, one package each under `com.audionekt.core`.

- Each module's public API is its `api` package (`com.audionekt.core.<module>.api`, marked `@NamedInterface("api")`). Other modules may depend only on types there.
- Everything else in a module (e.g. `<module>.internal`, persistence, controllers) is internal to it.
- A module never reads or writes another module's tables; it calls that module's `api`.
- `ModularityTest` runs Spring Modulith's `ApplicationModules.verify()`, so `./gradlew test` fails on any dependency into another module's internals or any cycle between modules.
