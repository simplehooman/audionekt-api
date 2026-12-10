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

/** What a user can save to their watchlist (`saved_items.item_type`). */
enum class SavedItemType(
    /** API and database value. */
    val value: String,
) {
    SHOW("show"),
    VENUE("venue"),
    PLACE("place"),
    ;

    companion object {
        fun of(value: String): SavedItemType? = entries.firstOrNull { it.value == value }
    }
}

/**
 * Which shows or venues a user may see, so saved items stay visible only while the item is. The
 * events module implements it; it depends on users, so users can't call `events.api`.
 */
interface SavedItemVisibility {
    /** The types this checks. */
    val types: Set<SavedItemType>

    /** The subset of [ids] of [type] that exist and [viewer] may see. */
    fun visible(
        viewer: CurrentUser,
        type: SavedItemType,
        ids: Collection<UUID>,
    ): Set<UUID>
}
