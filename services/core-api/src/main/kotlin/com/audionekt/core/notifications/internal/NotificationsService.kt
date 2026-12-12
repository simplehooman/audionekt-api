package com.audionekt.core.notifications.internal

import com.audionekt.core.events.api.EventsApi
import com.audionekt.core.events.api.ShowRef
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.NotFoundException
import com.audionekt.core.places.api.Page
import com.audionekt.core.social.api.FriendAccepted
import com.audionekt.core.social.api.FriendRequestCancelled
import com.audionekt.core.social.api.FriendRequestDeclined
import com.audionekt.core.social.api.FriendRequested
import com.audionekt.core.social.api.SavedItemType
import com.audionekt.core.social.api.SocialApi
import com.audionekt.core.social.api.UserBlocked
import com.audionekt.core.users.api.UsersApi
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** Unread notification count, returned by `GET /me/notifications/unread-count`. */
data class UnreadCount(
    /** Number of unread notifications. */
    val count: Long,
)

/**
 * Turns domain events into notifications and serves the signed-in user's notifications.
 *
 * Listeners run synchronously in the publisher's transaction, so a notification commits or rolls
 * back with the change that caused it, and a cancelled request can't race its own notification.
 * When this module becomes its own service, they become RabbitMQ consumers (ADR-0005).
 */
@Service
class NotificationsService(
    private val repository: NotificationsRepository,
    private val notifier: Notifier,
    private val users: UsersApi,
    private val social: SocialApi,
    private val events: EventsApi,
) {
    @EventListener
    fun on(event: FriendRequested) {
        val actor = users.findSummary(event.requesterId) ?: return
        notifier.notify(
            event.addresseeId,
            NotificationKind.FRIEND_REQUESTED,
            NotificationSummary(actorId = actor.id, actorHandle = actor.handle),
            requestKey(event.requestId),
        )
    }

    @EventListener
    fun on(event: FriendAccepted) {
        val actor = users.findSummary(event.addresseeId) ?: return
        notifier.notify(
            event.requesterId,
            NotificationKind.FRIEND_ACCEPTED,
            NotificationSummary(actorId = actor.id, actorHandle = actor.handle),
            "friend_accepted:${event.friendshipId}",
        )
    }

    @EventListener
    fun on(event: FriendRequestCancelled) = repository.deleteByDedupeKey(event.addresseeId, requestKey(event.requestId))

    @EventListener
    fun on(event: FriendRequestDeclined) = repository.deleteByDedupeKey(event.addresseeId, requestKey(event.requestId))

    @EventListener
    fun on(event: UserBlocked) = repository.deleteBetween(event.blockerId, event.blockedId)

    /**
     * Reminds everyone who saved a show due a reminder at [now] and may still see it, once per
     * user per show. Safe to run repeatedly or concurrently. Returns how many reminders it created.
     */
    fun remindShows(now: OffsetDateTime): Int {
        val shows = events.showsDueReminder(now).associateBy { it.id }
        if (shows.isEmpty()) return 0
        val showsBySaver = mutableMapOf<UUID, MutableList<ShowRef>>()
        social.saversOf(SavedItemType.SHOW, shows.keys).forEach { (showId, savers) ->
            savers.forEach { showsBySaver.getOrPut(it) { mutableListOf() } += shows.getValue(showId) }
        }
        var created = 0
        showsBySaver.forEach { (userId, saved) ->
            val user = users.findUser(userId) ?: return@forEach
            val visible = events.visibleShowIds(user, saved.map { it.id })
            saved.filter { it.id in visible }.forEach { show ->
                val summary = NotificationSummary(showId = show.id, showName = show.name)
                if (notifier.notify(userId, NotificationKind.SHOW_REMINDER, summary, "show_reminder:${show.id}") != null) {
                    created++
                }
            }
        }
        if (created > 0) log.info("Created {} show reminders", created)
        return created
    }

    /**
     * Notifies the savers of [change]'s show who may still see it: `show_cancelled` or
     * `show_rescheduled`, once per event. Records the event in `processed_events` in the same
     * transaction, so a redelivery creates nothing. Returns how many notifications it created.
     */
    @Transactional
    fun onShowChange(change: ShowChange): Int {
        if (!repository.markProcessed(change.eventId, ShowChanges.QUEUE)) {
            log.debug("Show change event {} already processed", change.eventId)
            return 0
        }
        val kind = change.kind ?: return 0
        val show = events.showRefs(listOf(change.showId)).singleOrNull() ?: return 0
        val summary = NotificationSummary(showId = show.id, showName = show.name)
        var created = 0
        social.saversOf(SavedItemType.SHOW, listOf(show.id))[show.id].orEmpty().forEach { userId ->
            val user = users.findUser(userId) ?: return@forEach
            if (show.id !in events.visibleShowIds(user, listOf(show.id))) return@forEach
            if (notifier.notify(userId, kind, summary, "${kind.value}:${change.eventId}") != null) created++
        }
        if (created > 0) log.info("Created {} {} notifications for show {}", created, kind.value, show.id)
        return created
    }

    fun list(
        cursor: String?,
        limit: Int,
    ): Page<Notification> {
        val me = users.requireCurrentUser().id
        val after =
            Cursor.decode(cursor, CURSOR_KIND)?.let {
                val at =
                    try {
                        OffsetDateTime.parse(it.key)
                    } catch (_: DateTimeParseException) {
                        throw InvalidParameterException("cursor", "invalid cursor")
                    }
                at to it.id
            }
        return Cursor.page(repository.list(me, after, limit), limit) { Cursor(CURSOR_KIND, it.createdAt.toString(), it.id) }
    }

    fun unreadCount(): UnreadCount = UnreadCount(repository.unreadCount(users.requireCurrentUser().id))

    @Transactional
    fun markRead(id: UUID) {
        if (!repository.markRead(users.requireCurrentUser().id, id)) throw NotFoundException("no notification $id")
    }

    @Transactional
    fun markAllRead() = repository.markAllRead(users.requireCurrentUser().id)

    private fun requestKey(requestId: UUID) = "friend_requested:$requestId"

    companion object {
        private const val CURSOR_KIND = "created_at"
        private val log = LoggerFactory.getLogger(NotificationsService::class.java)
    }
}
