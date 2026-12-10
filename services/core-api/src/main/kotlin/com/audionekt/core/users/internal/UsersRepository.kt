package com.audionekt.core.users.internal

import com.audionekt.core.users.api.UserLink
import com.audionekt.core.users.api.UserSummary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

/** Full row projection from the `users` table used internally by the users module. */
data class UserRecord(
    /** Stable user UUID. */
    val id: UUID,
    /** Case-insensitively unique public handle. */
    val handle: String,
    /** User-chosen display name shown in the UI. */
    val displayName: String,
    /** Optional short bio written by the user. */
    val bio: String?,
    /** Optional URL to the user's avatar image. */
    val avatarUrl: String?,
    /** Self-selected music genres associated with the user. */
    val genres: List<String>,
    /** Self-selected music-scene roles (e.g. drummer, promoter, engineer). */
    val roles: List<String>,
    /** External links shown on the user's profile, deserialized from `jsonb`. */
    val links: List<UserLink>,
    /** Optional metro UUID representing the user's home scene. */
    val homeMetroId: UUID?,
    /** Whether the user holds admin privileges. */
    val isAdmin: Boolean,
    /** Timestamp when the user row was created. */
    val createdAt: OffsetDateTime,
)

@Repository
class UsersRepository(
    private val jdbc: JdbcClient,
    private val objectMapper: ObjectMapper,
) {
    fun findById(id: UUID): UserRecord? =
        jdbc
            .sql(
                """
                SELECT id, handle, display_name, bio, avatar_url, genres, roles, links, home_metro_id, is_admin, created_at
                FROM users
                WHERE id = :id
                """,
            ).param("id", id)
            .query { rs, _ -> mapUser(rs) }
            .optional()
            .orElse(null)

    fun findByIdentity(
        provider: String,
        providerUserId: String,
    ): UserRecord? =
        jdbc
            .sql(
                """
                SELECT u.id, u.handle, u.display_name, u.bio, u.avatar_url, u.genres, u.roles, u.links,
                       u.home_metro_id, u.is_admin, u.created_at
                FROM users u
                JOIN identities i ON i.user_id = u.id
                WHERE i.provider = :provider AND i.provider_user_id = :provider_user_id
                """,
            ).param("provider", provider)
            .param("provider_user_id", providerUserId)
            .query { rs, _ -> mapUser(rs) }
            .optional()
            .orElse(null)

    fun findByHandle(handle: String): UserRecord? =
        jdbc
            .sql(
                """
                SELECT id, handle, display_name, bio, avatar_url, genres, roles, links, home_metro_id, is_admin, created_at
                FROM users
                WHERE lower(handle) = lower(:handle)
                """,
            ).param("handle", handle)
            .query { rs, _ -> mapUser(rs) }
            .optional()
            .orElse(null)

    /** Users with [ids] in that order, skipping unknown ids. */
    fun findByIds(ids: List<UUID>): List<UserRecord> {
        if (ids.isEmpty()) return emptyList()
        val byId =
            jdbc
                .sql(
                    """
                    SELECT id, handle, display_name, bio, avatar_url, genres, roles, links, home_metro_id, is_admin, created_at
                    FROM users
                    WHERE id IN (:ids)
                    """,
                ).param("ids", ids)
                .query { rs, _ -> mapUser(rs) }
                .list()
                .associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    fun handleExists(handle: String): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM users WHERE lower(handle) = lower(:handle))")
            .param("handle", handle)
            .query(Boolean::class.java)
            .single()

    fun handleTakenByOther(
        handle: String,
        userId: UUID,
    ): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM users WHERE lower(handle) = lower(:handle) AND id <> :id)")
            .param("handle", handle)
            .param("id", userId)
            .query(Boolean::class.java)
            .single()

    /** Overwrites every editable profile column of [user] and returns the stored row. */
    fun updateProfile(user: UserRecord): UserRecord =
        jdbc
            .sql(
                """
                UPDATE users
                SET handle = :handle,
                    display_name = :display_name,
                    bio = :bio,
                    genres = ARRAY(SELECT e FROM jsonb_array_elements_text(CAST(:genres AS jsonb)) WITH ORDINALITY AS t (e, n) ORDER BY n),
                    roles = ARRAY(SELECT e FROM jsonb_array_elements_text(CAST(:roles AS jsonb)) WITH ORDINALITY AS t (e, n) ORDER BY n),
                    links = CAST(:links AS jsonb),
                    home_metro_id = :home_metro_id,
                    updated_at = now()
                WHERE id = :id
                RETURNING id, handle, display_name, bio, avatar_url, genres, roles, links, home_metro_id, is_admin, created_at
                """,
            ).param("id", user.id)
            .param("handle", user.handle)
            .param("display_name", user.displayName)
            .param("bio", user.bio)
            .param("genres", objectMapper.writeValueAsString(user.genres))
            .param("roles", objectMapper.writeValueAsString(user.roles))
            .param("links", objectMapper.writeValueAsString(user.links))
            .param("home_metro_id", user.homeMetroId)
            .query { rs, _ -> mapUser(rs) }
            .single()

    fun createWithIdentity(
        handle: String,
        displayName: String,
        provider: String,
        providerUserId: String,
        providerUsername: String?,
        isAdmin: Boolean,
    ): UserRecord {
        val user =
            jdbc
                .sql(
                    """
                    INSERT INTO users (handle, display_name, is_admin)
                    VALUES (:handle, :display_name, :is_admin)
                    RETURNING id, handle, display_name, bio, avatar_url, genres, roles, links, home_metro_id, is_admin, created_at
                    """,
                ).param("handle", handle)
                .param("display_name", displayName)
                .param("is_admin", isAdmin)
                .query { rs, _ -> mapUser(rs) }
                .single()

        jdbc
            .sql(
                """
                INSERT INTO identities (user_id, provider, provider_user_id, provider_username)
                VALUES (:user_id, :provider, :provider_user_id, :provider_username)
                """,
            ).param("user_id", user.id)
            .param("provider", provider)
            .param("provider_user_id", providerUserId)
            .param("provider_username", providerUsername)
            .update()

        return user
    }

    fun markAdmin(userId: UUID) {
        jdbc
            .sql("UPDATE users SET is_admin = true, updated_at = now() WHERE id = :id AND NOT is_admin")
            .param("id", userId)
            .update()
    }

    fun findSummaries(userIds: Collection<UUID>): Map<UUID, UserSummary> {
        if (userIds.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT id, handle, display_name, avatar_url FROM users WHERE id IN (:ids)")
            .param("ids", userIds)
            .query { rs, _ ->
                UserSummary(
                    id = rs.getObject("id", UUID::class.java),
                    handle = rs.getString("handle"),
                    displayName = rs.getString("display_name"),
                    avatarUrl = rs.getString("avatar_url"),
                )
            }.list()
            .associateBy { it.id }
    }

    private fun mapUser(rs: ResultSet): UserRecord {
        val genres = (rs.getArray("genres")?.array as? Array<*>)?.map { it.toString() }.orEmpty()
        val roles = (rs.getArray("roles")?.array as? Array<*>)?.map { it.toString() }.orEmpty()
        val linksJson = rs.getString("links") ?: "[]"
        val links: List<UserLink> = objectMapper.readValue(linksJson, LINKS_TYPE)
        return UserRecord(
            id = rs.getObject("id", UUID::class.java),
            handle = rs.getString("handle"),
            displayName = rs.getString("display_name"),
            bio = rs.getString("bio"),
            avatarUrl = rs.getString("avatar_url"),
            genres = genres,
            roles = roles,
            links = links,
            homeMetroId = rs.getObject("home_metro_id", UUID::class.java),
            isAdmin = rs.getBoolean("is_admin"),
            createdAt = rs.getObject("created_at", OffsetDateTime::class.java),
        )
    }

    companion object {
        private val LINKS_TYPE = object : TypeReference<List<UserLink>>() {}
    }
}
