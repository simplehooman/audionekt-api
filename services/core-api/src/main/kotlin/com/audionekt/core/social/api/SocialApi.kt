package com.audionekt.core.social.api

import java.util.UUID

/**
 * Entry point other modules use to talk to the social module.
 * Implementations live in `com.audionekt.core.social.internal` and stay private to the module.
 */
interface SocialApi {
    /** Whether [a] and [b] are friends (an accepted friendship, in either direction). */
    fun areFriends(
        a: UUID,
        b: UUID,
    ): Boolean

    /** Whether either of [a] and [b] has blocked the other. */
    fun isBlocked(
        a: UUID,
        b: UUID,
    ): Boolean

    /** Everyone [userId] is friends with. */
    fun friendIds(userId: UUID): Set<UUID>

    /** Everyone [userId] has blocked or been blocked by. */
    fun blockedEitherWay(userId: UUID): Set<UUID>
}

/** Published (as a Spring application event) when [requesterId] sends [addresseeId] a friend request. */
data class FriendRequested(
    /** Friend request (friendship row) id. */
    val requestId: UUID,
    /** User who sent the request. */
    val requesterId: UUID,
    /** User who received it. */
    val addresseeId: UUID,
)

/**
 * Published when a friend request is accepted, including the mutual-request shortcut, where the
 * second request accepts the first instead of being sent.
 */
data class FriendAccepted(
    /** Friendship id. */
    val friendshipId: UUID,
    /** User who sent the original request. */
    val requesterId: UUID,
    /** User who accepted it. */
    val addresseeId: UUID,
)
