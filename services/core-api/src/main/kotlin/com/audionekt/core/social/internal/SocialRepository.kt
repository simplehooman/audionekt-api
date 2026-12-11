package com.audionekt.core.social.internal

import com.audionekt.core.places.api.Cursor
import com.audionekt.core.places.api.InvalidParameterException
import com.audionekt.core.places.api.Page
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

/** A row of `friendships`: a pending request, or an accepted friendship. */
data class FriendshipRow(
    /** Friendship id, also the request id. */
    val id: UUID,
    /** User who sent the request. */
    val requesterId: UUID,
    /** User who received it. */
    val addresseeId: UUID,
    /** `requested` or `accepted`. */
    val status: String,
    /** When the request was sent. */
    val createdAt: OffsetDateTime,
    /** When it was accepted; null while pending. */
    val acceptedAt: OffsetDateTime?,
) {
    fun other(userId: UUID): UUID = if (requesterId == userId) addresseeId else requesterId

    companion object {
        const val REQUESTED = "requested"
        const val ACCEPTED = "accepted"
    }
}

/** Another user and a timestamp, as listed on one of the signed-in user's pages. */
data class UserAt(
    /** Row id: the friendship id, or for blocks the blocked user's id. */
    val id: UUID,
    /** The other user. */
    val userId: UUID,
    /** Sort key: when the friendship was accepted, the request sent, or the block made. */
    val at: OffsetDateTime,
)

@Repository
class SocialRepository(
    private val jdbc: JdbcClient,
) {
    fun findById(id: UUID): FriendshipRow? =
        jdbc
            .sql("SELECT $FRIENDSHIP_COLUMNS FROM friendships WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> mapFriendship(rs) }
            .optional()
            .orElse(null)

    fun findPair(
        a: UUID,
        b: UUID,
    ): FriendshipRow? =
        jdbc
            .sql(
                """
                SELECT $FRIENDSHIP_COLUMNS FROM friendships
                WHERE least(requester_id, addressee_id) = least(:a, :b)
                  AND greatest(requester_id, addressee_id) = greatest(:a, :b)
                """,
            ).param("a", a)
            .param("b", b)
            .query { rs, _ -> mapFriendship(rs) }
            .optional()
            .orElse(null)

    fun insertRequest(
        requesterId: UUID,
        addresseeId: UUID,
    ): FriendshipRow =
        jdbc
            .sql(
                """
                INSERT INTO friendships (requester_id, addressee_id) VALUES (:requester_id, :addressee_id)
                RETURNING $FRIENDSHIP_COLUMNS
                """,
            ).param("requester_id", requesterId)
            .param("addressee_id", addresseeId)
            .query { rs, _ -> mapFriendship(rs) }
            .single()

    fun accept(id: UUID): FriendshipRow =
        jdbc
            .sql(
                """
                UPDATE friendships SET status = 'accepted', accepted_at = now()
                WHERE id = :id AND status = 'requested'
                RETURNING $FRIENDSHIP_COLUMNS
                """,
            ).param("id", id)
            .query { rs, _ -> mapFriendship(rs) }
            .single()

    fun delete(id: UUID) {
        jdbc.sql("DELETE FROM friendships WHERE id = :id").param("id", id).update()
    }

    fun deletePair(
        a: UUID,
        b: UUID,
    ): Int =
        jdbc
            .sql(
                """
                DELETE FROM friendships
                WHERE least(requester_id, addressee_id) = least(:a, :b)
                  AND greatest(requester_id, addressee_id) = greatest(:a, :b)
                """,
            ).param("a", a)
            .param("b", b)
            .update()

    /** [userId]'s friends, most recent friendship first. */
    fun friends(
        userId: UUID,
        limit: Int,
        cursor: String?,
    ): Page<UserAt> =
        page(
            kind = "friends",
            cursor = cursor,
            limit = limit,
            sql =
                """
                SELECT id, CASE WHEN requester_id = :user_id THEN addressee_id ELSE requester_id END AS user_id, accepted_at AS at
                FROM friendships
                WHERE status = 'accepted' AND (requester_id = :user_id OR addressee_id = :user_id)
                """,
            atColumn = "accepted_at",
            idColumn = "id",
            params = mapOf("user_id" to userId),
        )

    /** Pending requests [userId] received (`incoming`) or sent, newest first. */
    fun requests(
        userId: UUID,
        incoming: Boolean,
        limit: Int,
        cursor: String?,
    ): Page<UserAt> {
        val (mine, other) = if (incoming) "addressee_id" to "requester_id" else "requester_id" to "addressee_id"
        return page(
            kind = if (incoming) "incoming" else "outgoing",
            cursor = cursor,
            limit = limit,
            sql =
                """
                SELECT id, $other AS user_id, created_at AS at
                FROM friendships
                WHERE status = 'requested' AND $mine = :user_id
                """,
            atColumn = "created_at",
            idColumn = "id",
            params = mapOf("user_id" to userId),
        )
    }

    fun isBlockedEitherWay(
        a: UUID,
        b: UUID,
    ): Boolean =
        jdbc
            .sql(
                """
                SELECT EXISTS (
                    SELECT 1 FROM blocks
                    WHERE (blocker_id = :a AND blocked_id = :b) OR (blocker_id = :b AND blocked_id = :a)
                )
                """,
            ).param("a", a)
            .param("b", b)
            .query(Boolean::class.java)
            .single()

    fun friendIds(userId: UUID): Set<UUID> =
        jdbc
            .sql(
                """
                SELECT CASE WHEN requester_id = :user THEN addressee_id ELSE requester_id END AS id
                FROM friendships WHERE status = 'accepted' AND (requester_id = :user OR addressee_id = :user)
                """,
            ).param("user", userId)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) }
            .set()

    fun blockedEitherWay(userId: UUID): Set<UUID> =
        jdbc
            .sql(
                """
                SELECT blocked_id AS id FROM blocks WHERE blocker_id = :user
                UNION SELECT blocker_id FROM blocks WHERE blocked_id = :user
                """,
            ).param("user", userId)
            .query { rs, _ -> rs.getObject("id", UUID::class.java) }
            .set()

    fun hasBlocked(
        blockerId: UUID,
        blockedId: UUID,
    ): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM blocks WHERE blocker_id = :blocker AND blocked_id = :blocked)")
            .param("blocker", blockerId)
            .param("blocked", blockedId)
            .query(Boolean::class.java)
            .single()

    /** Which of [userIds] have blocked [viewerId]. */
    fun blockersOf(
        viewerId: UUID,
        userIds: Collection<UUID>,
    ): Set<UUID> {
        if (userIds.isEmpty()) return emptySet()
        return jdbc
            .sql("SELECT blocker_id FROM blocks WHERE blocked_id = :viewer AND blocker_id IN (:ids)")
            .param("viewer", viewerId)
            .param("ids", userIds)
            .query { rs, _ -> rs.getObject("blocker_id", UUID::class.java) }
            .list()
            .toSet()
    }

    fun block(
        blockerId: UUID,
        blockedId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO blocks (blocker_id, blocked_id) VALUES (:blocker, :blocked) ON CONFLICT DO NOTHING")
            .param("blocker", blockerId)
            .param("blocked", blockedId)
            .update()
    }

    fun unblock(
        blockerId: UUID,
        blockedId: UUID,
    ) {
        jdbc
            .sql("DELETE FROM blocks WHERE blocker_id = :blocker AND blocked_id = :blocked")
            .param("blocker", blockerId)
            .param("blocked", blockedId)
            .update()
    }

    /** Users [blockerId] blocked, most recent first. */
    fun blocks(
        blockerId: UUID,
        limit: Int,
        cursor: String?,
    ): Page<UserAt> =
        page(
            kind = "blocks",
            cursor = cursor,
            limit = limit,
            sql = "SELECT blocked_id AS id, blocked_id AS user_id, created_at AS at FROM blocks WHERE blocker_id = :user_id",
            atColumn = "created_at",
            idColumn = "blocked_id",
            params = mapOf("user_id" to blockerId),
        )

    /** Keyset page over [sql] ordered by ([atColumn], [idColumn]) descending. */
    private fun page(
        kind: String,
        cursor: String?,
        limit: Int,
        sql: String,
        atColumn: String,
        idColumn: String,
        params: Map<String, Any>,
    ): Page<UserAt> {
        val all = params.toMutableMap()
        val after =
            Cursor
                .decode(cursor, kind)
                ?.let {
                    all["cursor_at"] = parseInstant(it.key)
                    all["cursor_id"] = it.id
                    "AND ($atColumn, $idColumn) < (:cursor_at, :cursor_id)"
                }.orEmpty()
        all["limit"] = limit + 1
        val rows =
            jdbc
                .sql("$sql $after ORDER BY $atColumn DESC, $idColumn DESC LIMIT :limit")
                .params(all)
                .query { rs, _ ->
                    UserAt(
                        id = rs.getObject("id", UUID::class.java),
                        userId = rs.getObject("user_id", UUID::class.java),
                        at = rs.getObject("at", OffsetDateTime::class.java),
                    )
                }.list()
        return Cursor.page(rows, limit) { Cursor(kind, it.at.toString(), it.id) }
    }

    private fun parseInstant(value: String): OffsetDateTime =
        try {
            OffsetDateTime.parse(value)
        } catch (e: DateTimeParseException) {
            throw InvalidParameterException("cursor", "invalid cursor")
        }

    private fun mapFriendship(rs: ResultSet) =
        FriendshipRow(
            id = rs.getObject("id", UUID::class.java),
            requesterId = rs.getObject("requester_id", UUID::class.java),
            addresseeId = rs.getObject("addressee_id", UUID::class.java),
            status = rs.getString("status"),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
            acceptedAt = rs.getObject("accepted_at", OffsetDateTime::class.java),
        )

    companion object {
        private const val FRIENDSHIP_COLUMNS = "id, requester_id, addressee_id, status, created_at, accepted_at"
    }
}
