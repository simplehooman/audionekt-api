package com.audionekt.core.notifications.internal

import com.audionekt.core.notifications.api.NotificationKind
import com.audionekt.core.notifications.api.NotificationSummary
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

/** One notification as `GET /me/notifications` returns it. */
data class Notification(
    /** Notification id. */
    val id: UUID,
    /** What it is about. */
    @field:Schema(allowableValues = ["friend_requested", "friend_accepted", "show_reminder", "show_cancelled", "show_rescheduled"])
    val kind: String,
    /** Ids and safe display fields; fields that don't apply to the kind are left out. */
    val summary: NotificationSummary,
    /** When it was created. */
    val createdAt: OffsetDateTime,
    /** When the user read it, or null while unread. */
    val readAt: OffsetDateTime?,
)

/** SQL over the notifications module's own `notifications` table. */
@Repository
class NotificationsRepository(
    private val jdbc: JdbcClient,
) {
    private val columns =
        """
        id, kind, created_at, read_at, payload->>'actor_id' AS actor_id, payload->>'actor_handle' AS actor_handle,
        payload->>'show_id' AS show_id, payload->>'show_name' AS show_name
        """

    /** Inserts a notification, or returns null when [dedupeKey] already exists for [userId]. */
    fun insert(
        userId: UUID,
        kind: NotificationKind,
        summary: NotificationSummary,
        dedupeKey: String?,
    ): Notification? =
        jdbc
            .sql(
                """
                INSERT INTO notifications (user_id, kind, payload, dedupe_key)
                VALUES (:user, :kind, jsonb_strip_nulls(jsonb_build_object(
                    'actor_id', CAST(:actor_id AS uuid), 'actor_handle', CAST(:actor_handle AS text),
                    'show_id', CAST(:show_id AS uuid), 'show_name', CAST(:show_name AS text))), :dedupe_key)
                ON CONFLICT (user_id, dedupe_key) DO NOTHING
                RETURNING $columns
                """,
            ).param("user", userId)
            .param("kind", kind.value)
            .param("actor_id", summary.actorId)
            .param("actor_handle", summary.actorHandle)
            .param("show_id", summary.showId)
            .param("show_name", summary.showName)
            .param("dedupe_key", dedupeKey)
            .query { rs, _ -> notification(rs) }
            .optional()
            .orElse(null)

    /** Up to [limit] + 1 of [userId]'s notifications, newest first, after [after] (`created_at`, `id`). */
    fun list(
        userId: UUID,
        after: Pair<OffsetDateTime, UUID>?,
        limit: Int,
    ): List<Notification> {
        val params = mutableMapOf<String, Any>("user" to userId, "limit" to limit + 1)
        var where = "user_id = :user"
        after?.let {
            where += " AND (created_at, id) < (:after_at, :after_id)"
            params["after_at"] = it.first
            params["after_id"] = it.second
        }
        return jdbc
            .sql("SELECT $columns FROM notifications WHERE $where ORDER BY created_at DESC, id DESC LIMIT :limit")
            .params(params)
            .query { rs, _ -> notification(rs) }
            .list()
    }

    fun unreadCount(userId: UUID): Long =
        jdbc
            .sql("SELECT count(*) FROM notifications WHERE user_id = :user AND read_at IS NULL")
            .param("user", userId)
            .query(Long::class.java)
            .single()

    /** Marks one of [userId]'s notifications read (keeping the first read time); false if they have no such notification. */
    fun markRead(
        userId: UUID,
        id: UUID,
    ): Boolean =
        jdbc
            .sql("UPDATE notifications SET read_at = coalesce(read_at, now()) WHERE id = :id AND user_id = :user")
            .param("id", id)
            .param("user", userId)
            .update() > 0

    fun markAllRead(userId: UUID) {
        jdbc
            .sql("UPDATE notifications SET read_at = now() WHERE user_id = :user AND read_at IS NULL")
            .param("user", userId)
            .update()
    }

    /** Records that [consumer] handled [eventId]; false if it already had. */
    fun markProcessed(
        eventId: UUID,
        consumer: String,
    ): Boolean =
        jdbc
            .sql("INSERT INTO processed_events (event_id, consumer) VALUES (:event, :consumer) ON CONFLICT DO NOTHING")
            .param("event", eventId)
            .param("consumer", consumer)
            .update() == 1

    fun deleteByDedupeKey(
        userId: UUID,
        dedupeKey: String,
    ) {
        jdbc
            .sql("DELETE FROM notifications WHERE user_id = :user AND dedupe_key = :key")
            .param("user", userId)
            .param("key", dedupeKey)
            .update()
    }

    /** Deletes every notification either of [a] and [b] has about the other. */
    fun deleteBetween(
        a: UUID,
        b: UUID,
    ) {
        jdbc
            .sql(
                """
                DELETE FROM notifications
                WHERE (user_id = :a AND payload->>'actor_id' = :b_text) OR (user_id = :b AND payload->>'actor_id' = :a_text)
                """,
            ).param("a", a)
            .param("b", b)
            .param("a_text", a.toString())
            .param("b_text", b.toString())
            .update()
    }

    private fun notification(rs: ResultSet) =
        Notification(
            id = rs.getObject("id", UUID::class.java),
            kind = rs.getString("kind"),
            summary =
                NotificationSummary(
                    actorId = rs.getString("actor_id")?.let(UUID::fromString),
                    actorHandle = rs.getString("actor_handle"),
                    showId = rs.getString("show_id")?.let(UUID::fromString),
                    showName = rs.getString("show_name"),
                ),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
            readAt = rs.getObject("read_at", OffsetDateTime::class.java),
        )
}
