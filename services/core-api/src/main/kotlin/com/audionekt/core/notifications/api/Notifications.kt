package com.audionekt.core.notifications.api

import com.fasterxml.jackson.annotation.JsonInclude
import java.time.OffsetDateTime
import java.util.UUID

/** What a notification is about. */
enum class NotificationKind(
    /** Value stored in `notifications.kind` and sent to clients. */
    val value: String,
) {
    /** Someone sent the user a friend request. */
    FRIEND_REQUESTED("friend_requested"),

    /** Someone accepted the user's friend request. */
    FRIEND_ACCEPTED("friend_accepted"),

    /** A show the user saved starts within 24 hours (TBA shows: tomorrow). */
    SHOW_REMINDER("show_reminder"),

    /** A show the user saved was cancelled. */
    SHOW_CANCELLED("show_cancelled"),

    /** A show the user saved moved to another time. */
    SHOW_RESCHEDULED("show_rescheduled"),
    ;

    companion object {
        /** The kind stored as [value], or null if unknown. */
        fun of(value: String): NotificationKind? = entries.firstOrNull { it.value == value }
    }
}

/**
 * Safe display fields of a notification (ADR-0005): ids plus the actor's handle and the show's
 * name. Never a location or other private data. Clients fetch details through the API. Fields
 * that don't apply to the notification's kind are null and left out of JSON.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class NotificationSummary(
    /** User who caused the notification, for friend notifications. */
    val actorId: UUID? = null,
    /** That user's handle when the notification was created. */
    val actorHandle: String? = null,
    /** Show the notification is about, for show notifications. */
    val showId: UUID? = null,
    /** That show's name when the notification was created. */
    val showName: String? = null,
)

/**
 * Published (as a Spring application event) in the same transaction as each new notification.
 * P4-3 sends it to RabbitMQ as `notification.created`.
 */
data class NotificationCreated(
    /** New notification's id. */
    val notificationId: UUID,
    /** User it is for. */
    val userId: UUID,
    /** What it is about. */
    val kind: NotificationKind,
    /** When it was created. */
    val createdAt: OffsetDateTime,
    /** Safe display fields. */
    val summary: NotificationSummary,
)
