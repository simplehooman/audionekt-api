package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.GetMapping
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
    /** Repository persisting Spring Security contexts into HTTP sessions. */
    private val securityContextRepository: SecurityContextRepository,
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
        val authorities =
            buildList {
                add(SimpleGrantedAuthority("ROLE_USER"))
                if (user.isAdmin) add(SimpleGrantedAuthority("ROLE_ADMIN"))
            }
        val authentication =
            UsernamePasswordAuthenticationToken.authenticated(
                AuthenticatedUser(user.id),
                null,
                authorities,
            )
        val context = SecurityContextHolder.createEmptyContext().apply { this.authentication = authentication }
        SecurityContextHolder.setContext(context)
        // Force session creation before saving the SecurityContext into Spring Session JDBC.
        request.getSession(true)
        securityContextRepository.saveContext(context, request, response)
        return users.meResponse(user)
    }
}
