package com.audionekt.core.users.internal

import com.audionekt.core.FeatureFlags
import com.audionekt.core.Flag
import com.audionekt.core.FlagUser
import com.audionekt.core.users.api.CurrentUser
import com.audionekt.core.users.api.UnauthorizedException
import com.audionekt.core.users.api.UserSummary
import com.audionekt.core.users.api.UsersApi
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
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

    override fun findUser(userId: UUID): CurrentUser? =
        repository.findById(userId)?.let { CurrentUser(id = it.id, handle = it.handle, isAdmin = it.isAdmin) }

    fun requireCurrentUserRecord(): UserRecord {
        val principal =
            SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedUser
                ?: throw UnauthorizedException()
        return repository.findById(principal.userId) ?: throw UnauthorizedException()
    }

    /**
     * Applies [changes] to the signed-in user's profile. `home_metro_id` is checked by the
     * `users.home_metro_id` foreign key rather than a call into places, so places can depend on
     * users without a module cycle.
     */
    @Transactional
    fun updateProfile(changes: UpdateProfileRequest): UserRecord {
        val current = requireCurrentUserRecord()
        val handle = changes.handle?.let(ProfileRules::handle) ?: current.handle
        if (!handle.equals(current.handle, ignoreCase = true) && repository.handleTakenByOther(handle, current.id)) {
            throw handleConflict(handle)
        }
        val updated =
            current.copy(
                handle = handle,
                displayName = changes.displayName?.let(ProfileRules::displayName) ?: current.displayName,
                bio = if (changes.bio == null) current.bio else ProfileRules.bio(changes.bio.orElse(null)),
                genres = changes.genres?.let(ProfileRules::genres) ?: current.genres,
                roles = changes.roles?.let(ProfileRules::roles) ?: current.roles,
                links = changes.links?.let(ProfileRules::links) ?: current.links,
                homeMetroId = if (changes.homeMetroId == null) current.homeMetroId else changes.homeMetroId.orElse(null),
            )
        return try {
            repository.updateProfile(updated)
        } catch (e: DuplicateKeyException) {
            throw handleConflict(handle)
        } catch (e: DataIntegrityViolationException) {
            if (updated.homeMetroId != null && updated.homeMetroId != current.homeMetroId) {
                throw InvalidFieldException("home_metro_id", "no metro ${updated.homeMetroId}")
            }
            throw e
        }
    }

    private fun handleConflict(handle: String) =
        ErrorResponseException(
            HttpStatus.CONFLICT,
            ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "handle '$handle' is already in use"),
            null,
        )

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

    /**
     * Signs in with a provider identity. A known identity signs in its user and refreshes the
     * provider username and avatar. An unknown one creates a user, or, when [signedInUserId] is
     * set, links to that user. An identity owned by someone else is never merged.
     */
    @Transactional
    fun oauthLogin(
        profile: ProviderProfile,
        signedInUserId: UUID?,
    ): UserRecord {
        val existing = repository.findIdentity(profile.provider, profile.providerUserId)
        val signedIn = signedInUserId?.let { repository.findById(it) }
        val identity: IdentityRecord
        var user: UserRecord
        when {
            signedIn != null -> {
                if (existing != null && existing.userId != signedIn.id) throw IdentityInUseException(profile.provider)
                identity = existing ?: repository.createIdentity(signedIn.id, profile.provider, profile.providerUserId, profile.username)
                repository.updateIdentityUsername(identity.id, profile.username)
                user = signedIn
                if (user.avatarUrl == null && profile.avatarUrl != null) {
                    repository.updateAvatar(user.id, profile.avatarUrl)
                    user = user.copy(avatarUrl = profile.avatarUrl)
                }
            }

            existing != null -> {
                identity = existing
                repository.updateIdentityUsername(identity.id, profile.username)
                repository.updateAvatar(identity.userId, profile.avatarUrl)
                user = checkNotNull(repository.findById(identity.userId))
            }

            else -> {
                val handle = ProfileRules.handleCandidates(profile.username).first { !repository.handleExists(it) }
                user =
                    repository.createWithIdentity(
                        handle = handle,
                        displayName = ProfileRules.displayNameFrom(profile.displayName, handle),
                        provider = profile.provider,
                        providerUserId = profile.providerUserId,
                        providerUsername = profile.username,
                        isAdmin = false,
                        avatarUrl = profile.avatarUrl,
                    )
                identity = checkNotNull(repository.findIdentity(profile.provider, profile.providerUserId))
            }
        }
        profile.connections?.let { repository.replaceConnections(identity, it) }
        if (!user.isAdmin && authProperties.isAdminIdentity(profile.provider, profile.providerUserId)) {
            repository.markAdmin(user.id)
            user = user.copy(isAdmin = true)
        }
        return user
    }

    companion object {
        const val DEV_PROVIDER = "dev"
    }
}
