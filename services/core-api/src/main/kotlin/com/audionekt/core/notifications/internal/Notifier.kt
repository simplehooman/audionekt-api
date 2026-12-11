package com.audionekt.core.notifications.internal

import com.audionekt.core.notifications.api.NotificationCreated
import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import com.audionekt.core.social.api.SocialApi
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Creates notifications: the one place that inserts them and publishes [NotificationCreated]. */
@Component
class Notifier(
    private val repository: NotificationsRepository,
    private val social: SocialApi,
    private val events: ApplicationEventPublisher,
) {
    /**
     * Notifies [userId], joining the caller's transaction if there is one. Returns null, creating
     * nothing, when [dedupeKey] was already used for them or when they and the actor have blocked
     * each other either way.
     */
    @Transactional
    fun notify(
        userId: UUID,
        kind: NotificationKind,
        summary: NotificationSummary,
        dedupeKey: String? = null,
    ): Notification? {
        if (summary.actorId != null && social.isBlocked(userId, summary.actorId)) return null
        val created = repository.insert(userId, kind, summary, dedupeKey) ?: return null
        events.publishEvent(NotificationCreated(created.id, userId, kind, created.createdAt, created.summary))
        return created
    }
}
