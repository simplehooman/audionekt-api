package com.audionekt.core.notifications.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

/** Notifications configuration bound from `audionekt.notifications.*`. */
@ConfigurationProperties("audionekt.notifications")
data class NotificationsProperties(
    /** How often the show reminder job runs; it first runs one interval after startup. */
    val reminderInterval: Duration = Duration.ofMinutes(15),
    /** How many times a failing show change event is retried before it is dead-lettered. */
    val showChangeRetries: Int = 3,
    /** Wait before the first retry of a show change event; it doubles per retry, up to 10x this. */
    val showChangeRetryBackoff: Duration = Duration.ofSeconds(1),
)

/** Enables scheduling and binds [NotificationsProperties]. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(NotificationsProperties::class)
class NotificationsConfig

/** Runs [NotificationsService.remindShows] every `audionekt.notifications.reminder-interval`. */
@Component
class ShowReminderJob(
    private val notifications: NotificationsService,
) {
    private val clock: Clock = Clock.systemUTC()

    @Scheduled(
        fixedDelayString = "\${audionekt.notifications.reminder-interval:PT15M}",
        initialDelayString = "\${audionekt.notifications.reminder-interval:PT15M}",
    )
    fun run() {
        notifications.remindShows(OffsetDateTime.now(clock))
    }
}
