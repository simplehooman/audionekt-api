package com.audionekt.core.users.internal

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.users.api.CurrentUser
import com.audionekt.core.users.api.UnauthorizedException
import com.audionekt.core.users.api.UserSummary
import com.audionekt.core.users.api.UsersApi
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.ErrorResponseException
import java.util.UUID

/** Internal implementation of [UsersApi] managing user lookup, provisioning, and session identity. */
@Service
class UsersService(
    /** Repository for user and external identity persistence. */
    private val repository: UsersRepository,
    /** Auth configuration defining admin identities and dev-login settings. */
    private val authProperties: AuthProperties,
    private val featureFlags: FeatureFlags,
) : UsersApi {
    override fun currentUser(): CurrentUser? {
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedUser ?: return null
        val user = repository.findById(principal.userId) ?: return null
        return CurrentUser(id = user.id, handle = user.handle, isAdmin = user.isAdmin)
    }

    override fun requireCurrentUser(): CurrentUser = currentUser() ?: throw UnauthorizedException()

    override fun findSummary(userId: UUID): UserSummary? = repository.findSummaries(listOf(userId))[userId]

    override fun findSummaries(userIds: Collection<UUID>): Map<UUID, UserSummary> = repository.findSummaries(userIds)

    fun requireCurrentUserRecord(): UserRecord {
        val principal =
            SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedUser
                ?: throw UnauthorizedException()
        return repository.findById(principal.userId) ?: throw UnauthorizedException()
    }

    /** [user] as returned by `/me`, with feature flags evaluated for them. */
    fun meResponse(user: UserRecord): MeResponse =
        MeResponse(
            id = user.id,
            handle = user.handle,
            displayName = user.displayName,
            bio = user.bio,
            avatarUrl = user.avatarUrl,
            genres = user.genres,
            roles = user.roles,
            links = user.links,
            homeMetroId = user.homeMetroId,
            isAdmin = user.isAdmin,
            createdAt = user.createdAt,
            features = Features(diyShows = featureFlags.isEnabled(Flag.DIY_SHOWS, FlagUser(user.id, user.isAdmin))),
        )

    @Transactional
    fun devLogin(rawHandle: String): UserRecord {
        val handle = rawHandle.trim()
        if (handle.isEmpty()) {
            throw ErrorResponseException(
                HttpStatus.BAD_REQUEST,
                ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "handle must not be blank"),
                null,
            )
        }
        val providerUserId = handle.lowercase()
        val isAdmin = authProperties.isAdminIdentity(DEV_PROVIDER, providerUserId)

        val existing = repository.findByIdentity(DEV_PROVIDER, providerUserId)
        if (existing != null) {
            if (isAdmin && !existing.isAdmin) {
                repository.markAdmin(existing.id)
                return existing.copy(isAdmin = true)
            }
            return existing
        }

        if (repository.handleExists(handle)) {
            throw ErrorResponseException(
                HttpStatus.CONFLICT,
                ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "handle '$handle' is already in use"),
                null,
            )
        }

        return repository.createWithIdentity(
            handle = handle,
            displayName = handle,
            provider = DEV_PROVIDER,
            providerUserId = providerUserId,
            providerUsername = handle,
            isAdmin = isAdmin,
        )
    }

    companion object {
        const val DEV_PROVIDER = "dev"
    }
}
