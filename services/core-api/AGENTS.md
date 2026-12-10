# Core API conventions

Extends the root [AGENTS.md](../../AGENTS.md) for Kotlin code under `services/core-api`.

## KDoc on data classes

Document every Kotlin `data class` in `services/core-api` (public module API types, request/response DTOs, `@ConfigurationProperties`, session principals, and internal row records) with:

- A concise class-level KDoc explaining what the type represents.
- A concise one-line KDoc on each primary constructor property.

Example:

```kotlin
/** Authentication and session configuration bound from `audionekt.auth.*`. */
@ConfigurationProperties("audionekt.auth")
data class AuthProperties(
    /** Local-only dev login (`POST /auth/dev-login`). Off by default; forbidden with a production profile. */
    val devLogin: Boolean = false,
    /** Marks the session cookie `Secure`; true by default outside local development. */
    val cookieSecure: Boolean = true,
)
```
