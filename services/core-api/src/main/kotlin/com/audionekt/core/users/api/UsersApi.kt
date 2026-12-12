package com.audionekt.core.users.api

import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.ErrorResponseException
import java.util.UUID

/**
 * Entry point other modules use to talk to the users module.
 * Implementations live in `com.audionekt.core.users.internal` and stay private to the module.
 */
interface UsersApi {
    /** The currently signed-in user, or null when the request has no valid session. */
    fun currentUser(): CurrentUser?

    /** The currently signed-in user, throwing [UnauthorizedException] (401) when signed out. */
    fun requireCurrentUser(): CurrentUser

    /** Public summary of one user, or null if no such user exists. */
    fun findSummary(userId: UUID): UserSummary?

    /** Public summaries keyed by user id; unknown ids are omitted. */
    fun findSummaries(userIds: Collection<UUID>): Map<UUID, UserSummary>

    /**
     * Identity of any user, for work done outside their request (e.g. a scheduled job deciding
     * what they may see), or null if no such user exists.
     */
    fun findUser(userId: UUID): CurrentUser?
}

/** Minimal identity of the currently signed-in user, exposed to other modules. */
data class CurrentUser(
    /** Stable user UUID. */
    val id: UUID,
    /** Case-insensitively unique public handle. */
    val handle: String,
    /** Whether the user holds admin privileges. */
    val isAdmin: Boolean,
)

/** Public profile card for a user, safe to embed in cross-module responses. */
data class UserSummary(
    /** Stable user UUID. */
    val id: UUID,
    /** Case-insensitively unique public handle. */
    val handle: String,
    /** User-chosen display name shown in the UI. */
    val displayName: String,
    /** Optional URL to the user's avatar image. */
    val avatarUrl: String?,
)

/** External link shown on a user's profile (e.g. Bandcamp, Instagram, website). */
data class UserLink(
    /** Short human-readable label for the link. */
    val label: String,
    /** Target URL for the link. */
    val url: String,
)

/** A 401 rendered as application/problem+json. */
class UnauthorizedException(
    detail: String = "Authentication required",
) : ErrorResponseException(
        HttpStatus.UNAUTHORIZED,
        ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, detail),
        null,
    )

/**
 * Hides users from a viewer, e.g. a blocker from the user they blocked. Other modules implement
 * it (social does, with blocks) so the users module applies it without depending on them. Hidden
 * users' profiles 404 and they are left out of profile lists.
 */
fun interface UserVisibility {
    /** The subset of [userIds] that [viewerId] must not see. */
    fun hiddenFrom(
        viewerId: UUID,
        userIds: Collection<UUID>,
    ): Set<UUID>
}
