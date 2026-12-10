# Core API conventions

Extends the root [AGENTS.md](../../AGENTS.md) for Kotlin code under `services/core-api`.

## KDoc on types

Document every Kotlin type in `services/core-api` (`data class`, `class`, `interface`, `sealed class`, `sealed interface`, `enum class`, `value class`, `object`) with:

- A concise class- or type-level KDoc explaining what the type represents.
- A concise one-line KDoc on each primary constructor property, public property, and enum entry.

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
