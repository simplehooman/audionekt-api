package com.audionekt.core.users.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

/** Authentication and session configuration bound from `audionekt.auth.*`. */
@ConfigurationProperties("audionekt.auth")
data class AuthProperties(
    /** Local-only dev login (`POST /auth/dev-login`). Off by default; forbidden with a production profile. */
    val devLogin: Boolean = false,
    /** Marks the session cookie `Secure`; true by default outside local development. */
    val cookieSecure: Boolean = true,
    /** Comma-separated `provider:provider_user_id` identities marked `is_admin` on login. */
    val adminIdentities: String = "",
) {
    private val parsedAdminIdentities: Set<Pair<String, String>> by lazy {
        adminIdentities
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { entry ->
                val colon = entry.indexOf(':')
                if (colon <= 0 || colon == entry.lastIndex) {
                    null
                } else {
                    val provider = entry.substring(0, colon).trim().lowercase()
                    val rawId = entry.substring(colon + 1).trim()
                    val normalizedId = if (provider == "dev") rawId.lowercase() else rawId
                    provider to normalizedId
                }
            }.toSet()
    }

    fun isAdminIdentity(
        provider: String,
        providerUserId: String,
    ): Boolean {
        val normalizedProvider = provider.lowercase()
        val normalizedId = if (normalizedProvider == "dev") providerUserId.lowercase() else providerUserId
        return (normalizedProvider to normalizedId) in parsedAdminIdentities
    }
}

/**
 * Refuses to start the application when `AUTH_DEV_LOGIN=true` is combined with a production
 * Spring profile (`prod` or `production`).
 */
@Component
class DevLoginProductionGuard(
    properties: AuthProperties,
    environment: Environment,
) {
    init {
        if (properties.devLogin) {
            val active = environment.activeProfiles.map { it.lowercase() }
            if (active.any { it in PRODUCTION_PROFILES }) {
                throw IllegalStateException(
                    "AUTH_DEV_LOGIN=true is forbidden when a production profile (${active.joinToString()}) is active",
                )
            }
        }
    }

    companion object {
        private val PRODUCTION_PROFILES = setOf("prod", "production")
    }
}
