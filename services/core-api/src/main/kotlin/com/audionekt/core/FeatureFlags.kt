package com.audionekt.core

import com.launchdarkly.sdk.ContextKind
import com.launchdarkly.sdk.LDContext
import com.launchdarkly.sdk.server.Components
import com.launchdarkly.sdk.server.LDClient
import com.launchdarkly.sdk.server.LDConfig
import com.launchdarkly.sdk.server.subsystems.ComponentConfigurer
import com.launchdarkly.sdk.server.subsystems.DataSource
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID

// Feature flags live in the application's root package, outside the domain modules, so
// every module can use them (ADR-0008). Flags are evaluated only in the core API (and the BFF
// if ever needed) to stay within LaunchDarkly's free-plan service-connection limit.

/** Every flag the core API knows, keyed as in LaunchDarkly. All default to off. */
enum class Flag(
    /** Flag key in LaunchDarkly. */
    val key: String,
) {
    /** User-created (DIY) shows: create, edit, view (ADR-0008). */
    DIY_SHOWS("diy-shows"),

    /** Verified venue shows posted by managers of claimed venues. */
    VENUE_SHOWS("venue-shows"),
}

/** Who a flag is evaluated for: a signed-in user, or anonymous when null. */
data class FlagUser(
    /** Stable user UUID, the LaunchDarkly context key. */
    val id: UUID,
    /** Whether the user is an admin, sent as the `is_admin` context attribute. */
    val isAdmin: Boolean,
)

/** Boolean feature flags, evaluated server-side. */
interface FeatureFlags {
    /** Whether [flag] is on for [user] (anonymous when null). Off when LaunchDarkly is unavailable. */
    fun isEnabled(
        flag: Flag,
        user: FlagUser?,
    ): Boolean

    /** Every [Flag] for [user], keyed by flag key. */
    fun all(user: FlagUser?): Map<String, Boolean> = Flag.entries.associate { it.key to isEnabled(it, user) }
}

/** LaunchDarkly configuration bound from `audionekt.launchdarkly.*`. */
@ConfigurationProperties("audionekt.launchdarkly")
data class LaunchDarklyProperties(
    /** Server-side SDK key (`LAUNCHDARKLY_SDK_KEY`). Blank runs the SDK offline with every flag off. */
    val sdkKey: String = "",
)

@Component
class LaunchDarklyFeatureFlags(
    private val client: LDClient,
) : FeatureFlags {
    override fun isEnabled(
        flag: Flag,
        user: FlagUser?,
    ): Boolean = client.boolVariation(flag.key, context(user), false)

    private fun context(user: FlagUser?): LDContext =
        if (user == null) {
            ANONYMOUS
        } else {
            LDContext
                .builder(ContextKind.DEFAULT, user.id.toString())
                .set("is_admin", user.isAdmin)
                .build()
        }

    companion object {
        private val ANONYMOUS: LDContext = LDContext.builder("anonymous").anonymous(true).build()
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LaunchDarklyProperties::class)
class LaunchDarklyConfig {
    /**
     * With a [DataSource] configurer bean (tests register LaunchDarkly's `TestData`), flags come
     * from it. Otherwise a blank SDK key means offline, and a real key streams from LaunchDarkly.
     * `startWait` is zero, so startup never blocks on LaunchDarkly; until it connects, every flag
     * evaluates to its off default.
     */
    @Bean(destroyMethod = "close")
    fun ldClient(
        properties: LaunchDarklyProperties,
        dataSource: ObjectProvider<ComponentConfigurer<DataSource>>,
    ): LDClient {
        val override = dataSource.ifAvailable
        val builder = LDConfig.Builder().startWait(Duration.ZERO)
        when {
            override != null -> builder.dataSource(override).events(Components.noEvents())
            properties.sdkKey.isBlank() -> builder.offline(true)
        }
        val config = builder.build()
        return LDClient(properties.sdkKey.ifBlank { OFFLINE_SDK_KEY }, config)
    }

    companion object {
        /** LDClient needs a non-empty key even when offline or fed by a test data source. */
        private const val OFFLINE_SDK_KEY = "offline"
    }
}
