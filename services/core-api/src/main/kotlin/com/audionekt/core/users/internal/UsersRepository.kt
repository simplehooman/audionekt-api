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

data class UserRecord(
    val id: UUID,
    val handle: String,
    val displayName: String,
    val bio: String?,
    val avatarUrl: String?,
    val genres: List<String>,
    val roles: List<String>,
    val links: List<UserLink>,
    val homeMetroId: UUID?,
    val isAdmin: Boolean,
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

    fun handleExists(handle: String): Boolean =
        jdbc
            .sql("SELECT EXISTS (SELECT 1 FROM users WHERE lower(handle) = lower(:handle))")
            .param("handle", handle)
            .query(Boolean::class.java)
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
