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
}

data class CurrentUser(
    val id: UUID,
    val handle: String,
    val isAdmin: Boolean,
)

data class UserSummary(
    val id: UUID,
    val handle: String,
    val displayName: String,
    val avatarUrl: String?,
)

data class UserLink(
    val label: String,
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
