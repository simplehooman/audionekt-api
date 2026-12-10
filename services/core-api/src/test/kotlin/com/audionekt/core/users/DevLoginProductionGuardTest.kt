package com.audionekt.core.users

import com.audionekt.core.users.internal.AuthProperties
import com.audionekt.core.users.internal.DevLoginProductionGuard
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DevLoginProductionGuardTest {
    @Test
    fun `refuses startup when dev login is enabled with prod or production profile`() {
        for (profile in listOf("prod", "production", "PROD")) {
            val env = MockEnvironment().apply { setActiveProfiles(profile) }
            assertFailsWith<IllegalStateException> {
                DevLoginProductionGuard(AuthProperties(devLogin = true), env)
            }
        }
    }

    @Test
    fun `allows startup when dev login is off in production or on locally`() {
        DevLoginProductionGuard(
            AuthProperties(devLogin = false),
            MockEnvironment().apply { setActiveProfiles("prod") },
        )
        DevLoginProductionGuard(
            AuthProperties(devLogin = true),
            MockEnvironment().apply { setActiveProfiles("local") },
        )
        DevLoginProductionGuard(
            AuthProperties(devLogin = true),
            MockEnvironment(),
        )
    }

    @Test
    fun `parses ADMIN_IDENTITIES cleanly`() {
        val props = AuthProperties(adminIdentities = " discord:12345 , dev:Arun , malformed , :empty ")
        assertTrue(props.isAdminIdentity("discord", "12345"))
        assertTrue(props.isAdminIdentity("DISCORD", "12345"))
        assertTrue(props.isAdminIdentity("dev", "arun"))
        assertTrue(props.isAdminIdentity("dev", "ARUN"))
        assertFalse(props.isAdminIdentity("discord", "99999"))
        assertFalse(props.isAdminIdentity("twitch", "12345"))
    }
}
