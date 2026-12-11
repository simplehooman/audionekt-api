package com.audionekt.core.social.internal

import com.audionekt.core.places.api.Page
import com.audionekt.core.social.api.FriendAccepted
import com.audionekt.core.social.api.FriendRequestCancelled
import com.audionekt.core.social.api.FriendRequestDeclined
import com.audionekt.core.social.api.FriendRequested
import com.audionekt.core.social.api.SavedItemType
import com.audionekt.core.social.api.SocialApi
import com.audionekt.core.social.api.UserBlocked
import com.audionekt.core.users.api.UserSummary
import com.audionekt.core.users.api.UserVisibility
import com.audionekt.core.users.api.UsersApi
import org.springframework.context.ApplicationEventPublisher
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.ErrorResponseException
import java.time.OffsetDateTime
import java.util.UUID

/** A friend request or friendship, from the signed-in user's side. */
data class FriendshipView(
    /** Friendship id; for a pending request, the id to accept, decline or cancel. */
    val id: UUID,
    /** `requested` or `accepted`. */
    val status: String,
    /** The other user. */
    val user: UserSummary,
    /** When the request was sent. */
    val createdAt: OffsetDateTime,
    /** When it was accepted; null while pending. */
    val acceptedAt: OffsetDateTime?,
)

/** One entry of `GET /friends`. */
data class Friend(
    /** The friend. */
    val user: UserSummary,
    /** When the friendship was accepted. */
    val since: OffsetDateTime,
)

/** One entry of `GET /friends/requests`. */
data class FriendRequest(
    /** Request id, for accept, decline or cancel. */
    val id: UUID,
    /** The other user: the sender for incoming requests, the recipient for outgoing ones. */
    val user: UserSummary,
    /** When the request was sent. */
    val createdAt: OffsetDateTime,
)

/** One entry of `GET /blocks`. */
data class BlockedUser(
    /** The blocked user. */
    val user: UserSummary,
    /** When they were blocked. */
    val createdAt: OffsetDateTime,
)

/** Result of `POST /friends/requests`: [created] is false when it accepted their pending request instead. */
data class RequestOutcome(
    /** The request or, after the mutual-request shortcut, the friendship. */
    val friendship: FriendshipView,
    /** True when a new request was sent. */
    val created: Boolean,
)

@Service
class SocialService(
    private val repository: SocialRepository,
    private val users: UsersApi,
    private val events: ApplicationEventPublisher,
    private val savedItems: SavedItemsRepository,
) : SocialApi,
    UserVisibility {
    override fun areFriends(
        a: UUID,
        b: UUID,
    ): Boolean = repository.findPair(a, b)?.status == FriendshipRow.ACCEPTED

    override fun isBlocked(
        a: UUID,
        b: UUID,
    ): Boolean = repository.isBlockedEitherWay(a, b)

    override fun friendIds(userId: UUID): Set<UUID> = repository.friendIds(userId)

    override fun blockedEitherWay(userId: UUID): Set<UUID> = repository.blockedEitherWay(userId)

    override fun saversOf(
        type: SavedItemType,
        itemIds: Collection<UUID>,
    ): Map<UUID, Set<UUID>> = if (itemIds.isEmpty()) emptyMap() else savedItems.savers(type, itemIds)

    /** A blocker is invisible to the user they blocked. */
    override fun hiddenFrom(
        viewerId: UUID,
        userIds: Collection<UUID>,
    ): Set<UUID> = repository.blockersOf(viewerId, userIds)

    @Transactional
    fun request(targetId: UUID): RequestOutcome {
        val me = users.requireCurrentUser().id
        requireOther(me, targetId)
        requireVisibleUser(me, targetId)
        if (repository.hasBlocked(me, targetId)) throw conflict("you blocked this user; unblock them first")
        val existing = repository.findPair(me, targetId)
        when {
            existing == null -> {
                val created =
                    try {
                        repository.insertRequest(me, targetId)
                    } catch (e: DuplicateKeyException) {
                        throw conflict("a friend request between you already exists")
                    }
                events.publishEvent(FriendRequested(created.id, me, targetId))
                return RequestOutcome(view(created, me), created = true)
            }

            existing.status == FriendshipRow.ACCEPTED -> {
                throw conflict("you are already friends")
            }

            existing.requesterId == me -> {
                throw conflict("you already sent this user a friend request")
            }

            else -> {
                return RequestOutcome(acceptRow(existing, me), created = false)
            }
        }
    }

    @Transactional
    fun accept(requestId: UUID): FriendshipView {
        val me = users.requireCurrentUser().id
        val row = incomingRequest(requestId, me)
        return acceptRow(row, me)
    }

    @Transactional
    fun decline(requestId: UUID) {
        val me = users.requireCurrentUser().id
        val row = incomingRequest(requestId, me)
        repository.delete(row.id)
        events.publishEvent(FriendRequestDeclined(row.id, row.requesterId, row.addresseeId))
    }

    @Transactional
    fun cancel(requestId: UUID) {
        val me = users.requireCurrentUser().id
        val row = repository.findById(requestId)?.takeIf { it.requesterId == me } ?: throw notFound("no friend request $requestId")
        if (row.status != FriendshipRow.REQUESTED) throw conflict("that request was already accepted; unfriend instead")
        repository.delete(row.id)
        events.publishEvent(FriendRequestCancelled(row.id, row.requesterId, row.addresseeId))
    }

    @Transactional
    fun unfriend(friendId: UUID) {
        val me = users.requireCurrentUser().id
        requireOther(me, friendId)
        val row = repository.findPair(me, friendId)?.takeIf { it.status == FriendshipRow.ACCEPTED }
        row ?: throw notFound("you are not friends with $friendId")
        repository.delete(row.id)
    }

    fun friends(
        limit: Int,
        cursor: String?,
    ): Page<Friend> {
        val me = users.requireCurrentUser().id
        return withUsers(repository.friends(me, limit, cursor)) { row, user -> Friend(user, row.at) }
    }

    fun requests(
        incoming: Boolean,
        limit: Int,
        cursor: String?,
    ): Page<FriendRequest> {
        val me = users.requireCurrentUser().id
        return withUsers(repository.requests(me, incoming, limit, cursor)) { row, user -> FriendRequest(row.id, user, row.at) }
    }

    /** Blocking ends any friendship or pending request between the two, either way. */
    @Transactional
    fun block(targetId: UUID) {
        val me = users.requireCurrentUser().id
        requireOther(me, targetId)
        requireVisibleUser(me, targetId)
        repository.block(me, targetId)
        repository.deletePair(me, targetId)
        events.publishEvent(UserBlocked(me, targetId))
    }

    @Transactional
    fun unblock(targetId: UUID) {
        val me = users.requireCurrentUser().id
        requireOther(me, targetId)
        repository.unblock(me, targetId)
    }

    fun blocks(
        limit: Int,
        cursor: String?,
    ): Page<BlockedUser> {
        val me = users.requireCurrentUser().id
        return withUsers(repository.blocks(me, limit, cursor)) { row, user -> BlockedUser(user, row.at) }
    }

    private fun acceptRow(
        row: FriendshipRow,
        me: UUID,
    ): FriendshipView {
        val accepted = repository.accept(row.id)
        events.publishEvent(FriendAccepted(accepted.id, accepted.requesterId, accepted.addresseeId))
        return view(accepted, me)
    }

    private fun incomingRequest(
        requestId: UUID,
        me: UUID,
    ): FriendshipRow {
        val row = repository.findById(requestId)?.takeIf { it.addresseeId == me } ?: throw notFound("no friend request $requestId")
        if (row.status != FriendshipRow.REQUESTED) throw conflict("that request was already accepted")
        return row
    }

    private fun view(
        row: FriendshipRow,
        me: UUID,
    ): FriendshipView {
        val other = row.other(me)
        val user = users.findSummary(other) ?: throw notFound("no user $other")
        return FriendshipView(row.id, row.status, user, row.createdAt, row.acceptedAt)
    }

    private fun <T> withUsers(
        page: Page<UserAt>,
        map: (UserAt, UserSummary) -> T,
    ): Page<T> {
        val summaries = users.findSummaries(page.items.map { it.userId })
        return Page(page.items.mapNotNull { row -> summaries[row.userId]?.let { map(row, it) } }, page.nextCursor)
    }

    private fun requireOther(
        me: UUID,
        target: UUID,
    ) {
        if (me == target) throw badRequest("user_id", "you can't target yourself")
    }

    /** Unknown users, and users who blocked [me], both look like 404s. */
    private fun requireVisibleUser(
        me: UUID,
        target: UUID,
    ) {
        if (users.findSummary(target) == null || repository.hasBlocked(target, me)) throw notFound("no user $target")
    }

    private fun notFound(detail: String) =
        ErrorResponseException(HttpStatus.NOT_FOUND, ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, detail), null)

    private fun conflict(detail: String) =
        ErrorResponseException(HttpStatus.CONFLICT, ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, detail), null)

    private fun badRequest(
        field: String,
        detail: String,
    ) = ErrorResponseException(
        HttpStatus.BAD_REQUEST,
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply {
            title = "Invalid field"
            setProperty("field", field)
        },
        null,
    )
}
