package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.OffsetDateTime
import java.util.UUID

/** Wire representation of the currently signed-in user returned by `GET /me` and `POST /auth/dev-login`. */
data class MeResponse(
    /** Stable user UUID. */
    val id: UUID,
    /** Case-insensitively unique public handle. */
    val handle: String,
    /** User-chosen display name shown in the UI. */
    val displayName: String,
    /** Optional short bio written by the user. */
    val bio: String?,
    /** Optional URL to the user's avatar image. */
    val avatarUrl: String?,
    /** Self-selected music genres associated with the user. */
    val genres: List<String>,
    /** Self-selected music-scene roles (e.g. drummer, promoter, engineer). */
    val roles: List<String>,
    /** External links shown on the user's profile. */
    val links: List<UserLink>,
    /** Optional metro UUID representing the user's home scene. */
    val homeMetroId: UUID?,
    /** Whether the user holds admin privileges. */
    val isAdmin: Boolean,
    /** Timestamp when the user account was created. */
    val createdAt: OffsetDateTime,
    /** Feature flags evaluated for this user, so clients know what to show. */
    val features: Features,
)

/** Feature flags as they appear on `GET /me`, keyed by LaunchDarkly flag key. */
data class Features(
    /** User-created (DIY) shows (`diy-shows`). */
    @param:JsonProperty("diy-shows")
    @get:JsonProperty("diy-shows")
    val diyShows: Boolean,
)

/** Request body for `POST /auth/dev-login`. */
data class DevLoginRequest(
    /** Handle to create or reuse for the local dev identity. */
    val handle: String,
)

/** REST endpoints for session inspection, logout, and local dev login. */
@RestController
@Tag(name = "auth")
class AuthController(
    /** Users service managing accounts and current-session lookups. */
    private val users: UsersService,
    /** Auth configuration controlling dev login and cookie settings. */
    private val authProperties: AuthProperties,
    /** Helper that stores the authenticated user in Spring Session JDBC. */
    private val sessionSignIn: SessionSignIn,
) {
    @GetMapping("/me")
    @Operation(summary = "The currently signed-in user")
    fun me(): MeResponse = users.meResponse(users.requireCurrentUserRecord())

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Invalidate the current session")
    fun logout(request: HttpServletRequest) {
        request.getSession(false)?.invalidate()
        SecurityContextHolder.clearContext()
    }

    @PostMapping("/auth/dev-login")
    @Operation(summary = "Local-only development login; creates or reuses a user and starts a session")
    fun devLogin(
        @RequestBody body: DevLoginRequest,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): MeResponse {
        if (!authProperties.devLogin) {
            throw ErrorResponseException(
                HttpStatus.NOT_FOUND,
                ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Dev login is disabled"),
                null,
            )
        }
        val user = users.devLogin(body.handle)
        sessionSignIn.signIn(user.id, user.isAdmin, request, response)
        return users.meResponse(user)
    }

    /**
     * Spring Security's OAuth2 filter answers this route for enabled providers (a redirect to the
     * provider; signed in, it links the provider to the current user). It only reaches this method
     * for an unknown or unconfigured provider.
     */
    @GetMapping("/auth/login/{provider}")
    @ResponseStatus(HttpStatus.FOUND)
    @Operation(
        summary = "Start signing in with Discord or Twitch; redirects to the provider",
        description =
            "The provider redirects back to /auth/callback/{provider}, which signs the user in (or links the " +
                "provider when already signed in) and redirects to AUTH_SUCCESS_REDIRECT, with an auth_error " +
                "query parameter on failure. 404 when the provider is not configured.",
    )
    fun login(
        @PathVariable provider: String,
    ): Unit =
        throw ErrorResponseException(
            HttpStatus.NOT_FOUND,
            ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Sign-in with '$provider' is not available"),
            null,
        )
}
