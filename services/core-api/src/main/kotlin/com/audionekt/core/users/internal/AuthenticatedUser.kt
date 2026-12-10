package com.audionekt.core.users.internal

import java.io.Serializable
import java.security.Principal
import java.util.UUID

/**
 * Lightweight session principal stored inside Spring Security's context in `spring_session_attributes`.
 * Stores only the stable user id so profile and admin changes take effect immediately from Postgres.
 */
data class AuthenticatedUser(
    /** Stable UUID of the authenticated user in the `users` table. */
    val userId: UUID,
) : Principal,
    Serializable {
    override fun getName(): String = userId.toString()

    companion object {
        private const val serialVersionUID: Long = 1L
    }
}
